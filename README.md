# Atena Notes

App de notas offline-first, sem anúncios e sem telemetria. Duas frentes que
compartilham o mesmo modelo de dados:

| Pasta | O que é | Stack |
| --- | --- | --- |
| [`Android/`](Android) | Aplicativo Android | Kotlin, Jetpack Compose, Material 3, Room, Hilt, DataStore |
| [`linux-arch-kde/`](linux-arch-kde) | Port desktop com widget do KDE Plasma 6 | Kotlin, Compose Desktop (JVM), Room/SQLite, QML |

- Material 3; no desktop o esquema de cores segue o do sistema (KDE) e cai na mesma paleta canônica no Windows e no Linux
- Notas com bloqueio por PIN/biometria, arquivo, lixeira, categorias e busca
- Gestos de dois/três dedos no editor de notas (touchpad no Linux e tela no Android)
- A nota geral é sempre Markdown: o editor estiliza o texto ao vivo e o que é salvo (e sincronizado) é o Markdown cru
- 100% offline-first: os dados vivem no SQLite do aparelho
- Backup/restauração e importação/exportação
- Sincronização opcional entre Android e Linux pelo [`../server`](../server) (*last-write-wins*)
- Notas protegidas trafegam e ficam armazenadas apenas como ciphertext (AES-GCM)
- No Android, uma nota com senha própria também abre pela digital; o desktop
  continua pedindo a senha
- Widget flutuante para KDE Plasma 6, com janela própria para a nota geral

> **Fork:** o app mantém o nome interno e o pacote originais
> (`com.openappslabs.jotter`) para não quebrar compatibilidade nem o recebimento
> de correções do [Jotter](https://github.com/OpenAppsLabs/Jotter).

---

## 🤖 Android

O Gradle precisa saber onde está o Android SDK (`local.properties`, que não é
versionado):

```properties
sdk.dir=/home/SEU_USUARIO/Android/Sdk
```

```bash
cd Android

./gradlew :app:assembleDebug              # APK em app/build/outputs/apk/debug/
./gradlew :app:installDebug               # instala no aparelho conectado
./gradlew :app:testDebugUnitTest          # testes unitários
```

Build de release assinado, com as chaves em `Android/local.properties`:

```properties
storeFile=/caminho/para/jotter-release.jks
JOTTER_KEYSTORE_PASSWORD=sua-senha-do-keystore
JOTTER_KEY_ALIAS=alias-da-chave
JOTTER_KEY_PASSWORD=sua-senha-da-chave
```

```bash
cd Android && ./gradlew :app:assembleRelease
```

No monorepo, use o script da raiz — ele aponta o build para o cofre de
keystores fora do repositório, confere a assinatura do APK e copia o arquivo
para `~/Downloads/atena-apks`:

```bash
./scripts/android-release.sh --only notes
```

O cofre fica em `~/.config/atena/android-keys` (nada disso é versionado) e a
chave do Notas é a `notes.jks`, a mesma da release anterior. **Reinstalar com a
mesma assinatura atualiza por cima e preserva as notas**; se a chave for
recriada, o Android recusa a atualização e a única saída é desinstalar, o que
apaga os dados locais. Versão atual: **2.7.0** (`versionCode 15`).

No editor de notas do Android, os mesmos gestos funcionam na tela: 3 dedos para
cima abre as ações, 3 dedos para baixo desfaz, 2 dedos para a direita salva e
sai, 2 dedos para a esquerda volta à última nota aberta. Em aparelhos que usam
3 dedos para baixo para capturar screenshot, o sistema pode ficar com o gesto;
o app não força a captura.

### Digital nas notas criptografadas

Uma nota com senha própria pode ser aberta pela digital no Android. Ao definir
a senha (ou ao desbloquear com ela), o app oferece a digital; as mesmas opções
ficam em *ações da nota* → **Usar/remover digital nesta nota**. A digital nunca
substitui a senha: a tela da nota bloqueada mostra as duas opções.

O que fica guardado no aparelho é a chave da nota embrulhada por uma chave do
Android Keystore que só funciona depois da autenticação biométrica — o arquivo
fica fora do banco e não entra em sync nem em backup. Por isso o desktop (e
qualquer outro aparelho) continua pedindo a senha. Trocar as digitais
cadastradas invalida essa chave: a próxima abertura cai na senha e a digital
pode ser reativada em seguida.

---

## 🐧 Linux (desktop)

Port Compose Desktop, com o widget do painel do KDE Plasma 6.

```bash
cd linux-arch-kde

./gradlew :app:run                        # rodar direto
./gradlew :app:createDistributable        # app image com JRE embutido
./gradlew :app:packageAppImage            # AppImage
```

Saída: `linux-arch-kde/app/build/compose/binaries/main/app/jotter/`.

### Instalar como widget do KDE Plasma

O script instala o app, o lançador, o widget QML e o script do KWin (que tira
a janela da barra de tarefas, do paginador e do alternador de janelas —
Ctrl+Tab/Alt+Tab):

```bash
cd linux-arch-kde
./scripts/install.sh             # build + instala
./scripts/install.sh uninstall   # remove tudo
```

Para habilitar os gestos do touchpad no editor, instale com
`./scripts/install.sh --touchpad-gestures` (pede autorização uma vez para a
regra udev). Detalhes e conflitos com os gestos do Plasma estão no
[README do desktop](linux-arch-kde/README.md#gestos-do-touchpad).

Depois: botão direito no painel → **Adicionar widgets…** → **Jotter**. Se não
aparecer, recarregue o shell:

```bash
systemctl --user restart plasma-plasmashell
```

O script gera um `.desktop`, ícone em todos os tamanhos do hicolor e o helper
`~/.local/bin/jotter-toggle`. Versão atual: **2.5.0-linux.1**.

### Ícone

Gerado a partir de um SVG (fundo transparente). Depois de editá-lo:

```bash
cd linux-arch-kde/assets/branding
./render-icons.sh --install-into-theme
systemctl --user restart plasma-plasmashell
```

---

## 🔄 Sincronização

Opcional: sem servidor os apps continuam 100% offline. Em **Configurações →
Sincronização** informe o servidor e o token gerados pelo [`../server`](../server).
Os clients validam URL + token (`/api/v1/ping`) antes de salvar; conflitos são
resolvidos por *last-write-wins*.

Com o daemon do Atena Sync no mesmo celular (`127.0.0.1:18765`), o app adota o
token sozinho. Antes de cada rodada ele confere `/health` e, se o daemon estiver
parado (o ColorOS congela serviço em segundo plano), pede que ele suba pela
Activity invisível — o mesmo caminho que o teclado Atena usa. Em background a
rodada roda pelo WorkManager a cada 15 min, para nota escrita no desktop
aparecer mesmo com o app fechado.

Com o app aberto a rodada automática puxa o daemon em cadência curta: **1 s**
quando há peer de LAN, **10 s** quando o alvo é o daemon na mesma máquina (é um
round-trip em loopback; quem paga a rede é o daemon) e 5 min no resto. O botão
**Sincronizar agora** chama `POST /v1/streams/refresh` no daemon local: ele fala
com o par e com o hub naquele instante, em vez de esperar o ciclo de 10 s/60 s
dele — e o app puxa antes e depois desse round, para trazer e para empurrar.

---

## Licença

GNU GPL v3.0 — veja [`../LICENSE`](../LICENSE).

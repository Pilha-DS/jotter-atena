# Atena Notes para Linux

Port desktop do [Jotter](https://github.com/OpenAppsLabs/Jotter) feito com **Compose Desktop** (Kotlin/JVM), com integração opcional ao **KDE Plasma 6** na forma de um widget flutuante.

> Este diretório faz parte do monorepo **Atena Notes**, um fork do Jotter. Para visão geral, servidor de sincronização e build do app Android, veja o [README principal](../README.md).

## Requisitos

- JDK 21
- Linux com ambiente gráfico (X11 ou Wayland)
- Para o widget: KDE Plasma 6 + KWin (opcional)

O Gradle Wrapper já vem incluído; não é preciso instalar o Gradle.

## Rodar

```bash
./gradlew :app:run
```

## Empacotar

```bash
# Distribuição com JRE embutido
./gradlew :app:createDistributable
# saída: app/build/compose/binaries/main/app/jotter/

# AppImage portátil
./gradlew :app:packageAppImage
# saída: app/build/compose/binaries/main/app/
```

O formato principal é **AppImage** (funciona em Arch/KDE sem os empacotadores deb/rpm). Em máquinas Debian/Ubuntu com `dpkg` disponível, também é possível gerar `.deb` com `:app:packageDeb`.

## Instalar como widget do KDE Plasma

```bash
./scripts/install.sh             # build + instala app, lançador, plasmoid e script do KWin
./scripts/install.sh uninstall   # remove tudo
```

O que é instalado:

| Caminho | Conteúdo |
| --- | --- |
| `~/.local/opt/jotter` | app image com JRE embutido |
| `~/.local/bin/jotter-toggle` | helper para mostrar/esconder a janela |
| `~/.local/share/applications/jotter.desktop` | entrada no menu de aplicativos |
| `~/.local/share/icons/hicolor/256x256/apps/jotter.png` | ícone |
| `~/.local/share/plasma/plasmoids/org.jotter.widget` | widget do painel |
| `~/.local/share/kwin/scripts/jotter-widget` | janela fora da barra de tarefas, do paginador e do Ctrl+Tab |

Depois de instalar, adicione o widget: botão direito no painel → **Adicionar widgets…** → **Jotter**. Se ele não aparecer na lista:

```bash
systemctl --user restart plasma-plasmashell
```

### Atalho global

A entrada `.desktop` declara `X-KDE-Shortcuts=Meta+N`, então o **Super+N** abre e fecha o Jotter de qualquer lugar, mesmo com a janela escondida. O atalho é registrado pelo KGlobalAccel e aparece em **Configurações do sistema → Atalhos → Aplicativos → Jotter**, onde pode ser trocado. Se o atalho não responder logo após uma reinstalação:

```bash
kbuildsycoca6 --noincremental
```

## Gestos do touchpad

O editor de notas aceita gestos de dois e três dedos. No KDE Wayland o
compositor fica com os gestos de três dedos e o AWT não entrega o scroll
horizontal, então o app lê o fluxo multitouch do próprio touchpad. Isso precisa
de acesso de leitura a `/dev/input/event*`:

```bash
./scripts/install.sh --touchpad-gestures
```

O comando instala o app normalmente e pede autorização (`pkexec`) uma única vez
para criar `/etc/udev/rules.d/70-jotter-touchpad.rules`. A regra dá `uaccess`
(usuário da sessão ativa) somente a dispositivos marcados como touchpad; teclado
não é lido. O `uninstall` remove a regra junto com o app.

| Gesto | Ação |
| --- | --- |
| 3 dedos para cima | abre as configurações da nota |
| 3 dedos para baixo | desfaz as alterações ainda não salvas |
| 2 dedos da esquerda para a direita | salva e sai da nota |
| 2 dedos da direita para a esquerda | vai para a última nota aberta |

O editor acompanha os dedos em tempo real e volta sozinho se o gesto for
pequeno. Sair, trocar de nota e abrir as configurações salva o que estava sendo
digitado antes da ação.

Coisas a saber:

- **Conflito com o Plasma:** desligue ou troque os gestos de três dedos em
  **Configurações do Sistema → Touchpad → Gestos**. O compositor continua
  reagindo aos gestos dele, então os dois lados podem disparar juntos.
- Se o gesto não funcionar logo depois da instalação, saia e entre na sessão
  (ou desconecte/reconecte um touchpad externo).
- O app registra no `~/.cache/jotter/jotter.log` se não conseguiu abrir o
  touchpad. Sem a regra, o resto do app continua funcionando normalmente.
- Um app lendo o touchpad diretamente só funciona fora de sandboxes (Flatpak
  precisaria de `--device=all`).

## Dados

As notas ficam no SQLite local do usuário (Room/SQLite). A sincronização com o servidor é configurada em **Configurações → Sincronização** e é opcional.

## Janelas do desktop

O Jotter é um widget: as janelas ficam em uma fileira, presas umas às outras, e a linha inteira desliza para caber na tela quando chega perto de uma borda.

| Janela | Onde fica | Para quê |
| --- | --- | --- |
| notas | centro | a lista e as notas |
| nota geral | à direita | o rascunho sem título, salvo no banco |

Nenhuma dessas janelas é uma "janela" para o gerenciador de janelas: o script do KWin (`~/.local/share/kwin/scripts/jotter-widget`) marca todas com `skipTaskbar`, `skipPager` e `skipSwitcher`, então elas não entram na barra de tarefas, no paginador nem no **Ctrl+Tab/Alt+Tab**. Se depois de atualizar o projeto alguma voltar a aparecer no alternador, saia e entre na sessão: o KWin só relê o JS de um script que já estava carregado quando o compositor iniciou.

## Cores

Todas as janelas usam o mesmo esquema de cores, calculado uma única vez pelo processo principal:

- O esquema vem do sistema, lido de `~/.config/kdeglobals`: fundo de `Colors:Window`, accent de `General/AccentColor` (ou `Colors:Selection`), cor de erro de `Colors:View/ForegroundNegative`.
- O arquivo é relido a cada 2 segundos, então trocar o esquema de cores ou o accent no Plasma repinta o app sem reiniciar.
- Em **Configurações → Aparência** o interruptor **Cores dinâmicas** desliga essa leitura e usa a paleta canônica do app.
- Sem `kdeglobals` (Windows, sessão X11 sem KDE) a paleta canônica é usada. Ela é a mesma em qualquer sistema, então o app tem a mesma cara no Windows e no Linux.
- Fundo e superfície são a mesma cor: o cartão e as telas dentro dele não ficam em tons diferentes. O relevo vem só dos níveis de container do Material.

Forçar **Claro** ou **Escuro** em Aparência ignora a paleta do sistema quando ela contraria o tema escolhido — um tema claro em um desktop escuro usaria a paleta canônica clara.

## Problemas comuns

**A janela abriu toda preta.** É o Skia não conseguindo criar o contexto gráfico logo depois de uma troca de binário (aconteceu uma vez, numa atualização). Fechar e abrir de novo resolve. Se repetir, rode com renderização por software para confirmar que é a GPU:

```bash
SKIKO_RENDER_API=SOFTWARE ~/.local/opt/jotter/bin/jotter
```

Se assim desenhar normalmente, o problema é o driver da GPU (no híbrido Intel + NVIDIA, confira qual está ativo). Nada é perdido: as notas já salvas estão no SQLite e o rascunho é gravado ao fechar.

**No console aparece `pure virtual method called` ao sair.** É o launcher nativo do app image terminando o logger durante o `exit`; acontece desde antes dos gestos, gera um coredump pequeno no `systemd-coredump` e não afeta dados. Os `SIGABRT` de `jotter` no `coredumpctl list jotter` são esses.

## Estrutura

```
linux/
├── app/            # aplicativo Compose Desktop
├── kde/            # widget Plasma (QML) e script do KWin
├── scripts/        # install.sh e jotter-toggle
└── packaging/      # recursos de empacotamento
```

Versão atual: **2.5.0-linux.1**.

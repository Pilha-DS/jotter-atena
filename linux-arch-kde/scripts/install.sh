#!/usr/bin/env bash
#
# Installs Jotter as a KDE Plasma widget for the current user.
#
#   ./scripts/install.sh            build + install (app, launcher, plasmoid, KWin script)
#   ./scripts/install.sh --touchpad-gestures
#                                    same, and grant read-only access to the touchpad
#                                    so two/three-finger editor gestures work
#   ./scripts/install.sh uninstall  remove everything that was installed
#
# Layout after installing:
#   ~/.local/opt/jotter                    app image (bundled JRE)
#   ~/.local/bin/jotter-toggle             show/hide helper used by the plasmoid
#   ~/.local/share/applications/jotter.desktop
#   ~/.local/share/icons/hicolor/256x256/apps/jotter.png
#   ~/.local/share/plasma/plasmoids/org.jotter.widget
#   ~/.local/share/kwin/scripts/jotter-widget
#   /etc/udev/rules.d/70-jotter-touchpad.rules  (only with --touchpad-gestures)
#
set -euo pipefail

APP_ID="jotter"
PLASMOID_ID="org.jotter.widget"
KWIN_SCRIPT_ID="jotter-widget"

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}"
OPT_DIR="$HOME/.local/opt/$APP_ID"
DESKTOP_DIR="$DATA_HOME/applications"
ICON_DIR="$DATA_HOME/icons/hicolor/256x256/apps"
PLASMOID_DIR="$DATA_HOME/plasma/plasmoids/$PLASMOID_ID"
KWIN_SCRIPT_DIR="$DATA_HOME/kwin/scripts/$KWIN_SCRIPT_ID"
BIN_DIR="$HOME/.local/bin"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/jotter"
TOUCHPAD_RULE="/etc/udev/rules.d/70-jotter-touchpad.rules"

uninstall() {
    echo "==> Removing Jotter"
    rm -rf "$OPT_DIR" "$PLASMOID_DIR" "$KWIN_SCRIPT_DIR"
    rm -f "$BIN_DIR/jotter-toggle" "$DESKTOP_DIR/jotter.desktop" "$ICON_DIR/jotter.png"

    remove_touchpad_rule

    if command -v kwriteconfig6 >/dev/null 2>&1; then
        kwriteconfig6 --file kwinrc --group Plugins --key "${KWIN_SCRIPT_ID}Enabled" false
        if command -v qdbus6 >/dev/null 2>&1; then
            qdbus6 org.kde.KWin /KWin reconfigure >/dev/null 2>&1 || true
        fi
    fi

    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "$DESKTOP_DIR" >/dev/null 2>&1 || true
    fi
    echo "Done."
}

install_icon() {
    mkdir -p "$ICON_DIR"
    cp -f "$PROJECT_DIR/app/src/main/resources/icons/jotter.png" "$ICON_DIR/$APP_ID.png"
    if command -v gtk-update-icon-cache >/dev/null 2>&1; then
        gtk-update-icon-cache -f -t "$DATA_HOME/icons/hicolor" >/dev/null 2>&1 || true
    fi
}

install_app() {
    echo "==> Building app image (createDistributable)"
    (cd "$PROJECT_DIR" && ./gradlew :app:createDistributable --console=plain)

    local built="$PROJECT_DIR/app/build/compose/binaries/main/app/$APP_ID"
    if [[ ! -x "$built/bin/$APP_ID" ]]; then
        echo "error: launcher not found at $built/bin/$APP_ID" >&2
        exit 1
    fi

    echo "==> Installing app to $OPT_DIR"
    rm -rf "$OPT_DIR"
    mkdir -p "$OPT_DIR"
    cp -r "$built/." "$OPT_DIR/"
}

install_launcher() {
    echo "==> Installing launcher to $BIN_DIR/jotter-toggle"
    mkdir -p "$BIN_DIR"
    install -m 755 "$PROJECT_DIR/scripts/jotter-toggle" "$BIN_DIR/jotter-toggle"

    echo "==> Registering desktop entry"
    mkdir -p "$DESKTOP_DIR"
    cat > "$DESKTOP_DIR/$APP_ID.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Jotter
GenericName=Notes
Comment=Quick notes widget for your desktop
Exec=$BIN_DIR/jotter-toggle
Icon=$APP_ID
Terminal=false
Categories=Utility;TextTools;
Keywords=notes;jotter;notas;
StartupNotify=false
StartupWMClass=jotter
# Global shortcut registered by KGlobalAccel (System Settings -> Shortcuts).
X-KDE-Shortcuts=Meta+N
EOF

    if command -v update-desktop-database >/dev/null 2>&1; then
        update-desktop-database "$DESKTOP_DIR" >/dev/null 2>&1 || true
    fi
}

install_plasmoid() {
    echo "==> Installing Plasma widget to $PLASMOID_DIR"

    # Catch QML type errors (e.g. Plasma 5 types removed in Plasma 6) before
    # installing, otherwise the panel only shows an "error loading" popup.
    local lint="/usr/lib/qt6/bin/qmllint"
    if [[ -x "$lint" ]]; then
        if ! "$lint" "$PROJECT_DIR/kde/jotter-widget/contents/ui/main.qml"; then
            echo "error: QML inválido em kde/jotter-widget/contents/ui/main.qml" >&2
            exit 1
        fi
    fi

    rm -rf "$PLASMOID_DIR"
    mkdir -p "$PLASMOID_DIR"
    cp -r "$PROJECT_DIR/kde/jotter-widget/." "$PLASMOID_DIR/"
}

# A running KWin keeps the previous JS in memory when the file is only
# replaced: toggling the plugin off/on is what forces a fresh load. Without
# that, an upgrade would only take effect at the next login.
enable_kwin_script() {
    if ! command -v kwriteconfig6 >/dev/null 2>&1; then
        echo "    (kwriteconfig6 not found; enable \"$KWIN_SCRIPT_ID\" in System Settings -> KWin Scripts)"
        return 0
    fi
    if command -v qdbus6 >/dev/null 2>&1; then
        kwriteconfig6 --file kwinrc --group Plugins --key "${KWIN_SCRIPT_ID}Enabled" false
        qdbus6 org.kde.KWin /KWin reconfigure >/dev/null 2>&1 || true
    fi
    kwriteconfig6 --file kwinrc --group Plugins --key "${KWIN_SCRIPT_ID}Enabled" true
    if command -v qdbus6 >/dev/null 2>&1; then
        qdbus6 org.kde.KWin /KWin reconfigure >/dev/null 2>&1 || true
    fi
}

install_kwin_script() {
    echo "==> Installing KWin script (keeps the window out of taskbar/pager/Ctrl+Tab)"
    rm -rf "$KWIN_SCRIPT_DIR"
    mkdir -p "$KWIN_SCRIPT_DIR"
    cp -r "$PROJECT_DIR/kde/kwin-script/." "$KWIN_SCRIPT_DIR/"
    enable_kwin_script
}

# KWin keeps touchpad swipes and AWT does not deliver horizontal wheel events,
# so the editor reads the touchpad's own multitouch stream. That needs read
# access to /dev/input/event*; uaccess grants it to the user on the active seat
# only, and only for devices tagged as touchpads. Keyboards are never touched.
install_touchpad_rule() {
    echo "==> Granting read access to the touchpad (root, one-time rule)"
    if ! command -v pkexec >/dev/null 2>&1; then
        cat >&2 <<EOF
pkexec not found; create $TOUCHPAD_RULE manually as root with:
  SUBSYSTEM=="input", KERNEL=="event*", ENV{ID_INPUT_TOUCHPAD}=="1", TAG+="uaccess"
  SUBSYSTEM=="input", KERNEL=="event*", ATTRS{name}=="*ouchpad*", TAG+="uaccess"
then run:
  udevadm control --reload-rules && udevadm trigger --subsystem-match=input
EOF
        return 0
    fi

    if ! pkexec sh -c "cat > '$TOUCHPAD_RULE' && udevadm control --reload-rules && udevadm trigger --subsystem-match=input" <<'EOF'
SUBSYSTEM=="input", KERNEL=="event*", ENV{ID_INPUT_TOUCHPAD}=="1", TAG+="uaccess"
SUBSYSTEM=="input", KERNEL=="event*", ATTRS{name}=="*ouchpad*", TAG+="uaccess"
EOF
    then
        echo "warning: touchpad access was not granted; gestures stay disabled" >&2
        return 0
    fi
    echo "    Installed $TOUCHPAD_RULE"
    echo "    If gestures do not start immediately, log out and back in."
}

remove_touchpad_rule() {
    [[ -f "$TOUCHPAD_RULE" ]] || return 0
    echo "==> Removing touchpad access rule"
    if ! command -v pkexec >/dev/null 2>&1; then
        echo "warning: remove $TOUCHPAD_RULE manually and run udevadm trigger" >&2
        return 0
    fi
    if ! pkexec sh -c "rm -f '$TOUCHPAD_RULE' && udevadm control --reload-rules && udevadm trigger --subsystem-match=input"; then
        echo "warning: could not remove $TOUCHPAD_RULE" >&2
    fi
}

MODE="install"
TOUCHPAD_GESTURES=0
for arg in "$@"; do
    case "$arg" in
        uninstall) MODE="uninstall" ;;
        --touchpad-gestures) TOUCHPAD_GESTURES=1 ;;
        -h|--help)
            sed -n '2,18p' "$0"
            exit 0
            ;;
        *)
            echo "error: unknown option: $arg" >&2
            exit 2
            ;;
    esac
done

if [[ "$MODE" == "uninstall" ]]; then
    uninstall
    exit 0
fi

install_app
install_icon
install_launcher
install_plasmoid
install_kwin_script

if [[ "$TOUCHPAD_GESTURES" -eq 1 ]]; then
    install_touchpad_rule
fi

# Leftovers from older builds: the IPC directory used to be the runtime dir
# itself, and the published path may point to the previous layout.
rm -f "$CONFIG_DIR/ipc-dir"
if [[ -n "${XDG_RUNTIME_DIR:-}" ]]; then
    rm -f "$XDG_RUNTIME_DIR/jotter.lock" "$XDG_RUNTIME_DIR/jotter.status.json" \
        "$XDG_RUNTIME_DIR/jotter.toggle" 2>/dev/null || true
fi

cat <<EOF

==> Installed.

Add the widget to a panel:
  right click the panel -> "Add Widgets..." -> search for "Jotter"

If the widget does not show up in that list, reload the shell:
  systemctl --user restart plasma-plasmashell

Day to day:
  panel icon    shows/hides the notes widget
  Super+N       same, from anywhere in the session
  drag the top 12px of the card to move it around the desktop
EOF

if [[ "$TOUCHPAD_GESTURES" -eq 1 ]]; then
    cat <<'EOF'

Touchpad gestures in a note:
  three fingers up     note settings
  three fingers down   undo unsaved changes
  two fingers right    save and exit
  two fingers left     last opened note

EOF
else
    cat <<'EOF'

Touchpad gestures in a note (enable with --touchpad-gestures):
  three fingers up     note settings
  three fingers down   undo unsaved changes
  two fingers right    save and exit
  two fingers left     last opened note

EOF
fi


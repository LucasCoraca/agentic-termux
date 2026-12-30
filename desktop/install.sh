#!/bin/sh
# Adds the app to your applications menu and `agentic-desktop` to ~/.local/bin. Both point here,
# so keep this folder. Undo with: ./install.sh remove
set -e
root=$(dirname "$(readlink -f "$0")")
data=${XDG_DATA_HOME:-$HOME/.local/share}
entry="$data/applications/com.agentic.Desktop.desktop"
icon="$data/icons/hicolor/scalable/apps/com.agentic.Desktop.svg"
link="$HOME/.local/bin/agentic-desktop"
if [ "$1" = remove ]; then
    rm -f "$entry" "$icon" "$link"
    # What it set for itself: routines, alarms, reading notifications.
    units=${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user
    for unit in "$units"/agentic-*.timer "$units"/agentic-notifications.service; do
        [ -e "$unit" ] && systemctl --user disable --now "$(basename "$unit")" 2>/dev/null || true
    done
    rm -f "$units"/agentic-*.timer "$units"/agentic-*.service
    echo "Removed. Conversations and settings are still in ~/.local/share/agentic-desktop and ~/.config/agentic-desktop."
    exit
fi
[ -x "$root/daemon/build/install/daemon/bin/daemon" ] || "$root/build.sh"
mkdir -p "$(dirname "$entry")" "$(dirname "$icon")" "$(dirname "$link")"
cp "$root/ui/data/icons/hicolor/scalable/apps/com.agentic.Desktop.svg" "$icon"
ln -sfn "$root/bin/agentic-desktop" "$link"
cat > "$entry" <<END
[Desktop Entry]
Type=Application
Name=Agent
Comment=An AI agent that works with your files and commands
Exec="$root/bin/agentic-desktop"
Icon=com.agentic.Desktop
Categories=Utility;
StartupWMClass=com.agentic.Desktop
Terminal=false
END
echo "Installed as “Agent” in the applications menu. Opening it now."
if [ -n "$WAYLAND_DISPLAY$DISPLAY" ]; then
    setsid -f "$root/bin/agentic-desktop" >/dev/null 2>&1  # Outlives this terminal.
fi

#!/bin/sh
# Gỡ Action Hub desktop client. Mặc định GIỮ config (chứa APP_TOKEN) và
# state dedupe để cài lại không phải nhập token; thêm --purge để xoá cả hai.
# Script không bao giờ in token.
set -eu
umask 077

DATA_DIR="$HOME/.local/share/action-hub"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/action-hub"
STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/action-hub"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
PURGE=0

case "${1:-}" in
    "") ;;
    --purge) PURGE=1 ;;
    *)
        echo "Cách dùng: $0 [--purge]" >&2
        exit 2
        ;;
esac

if command -v systemctl >/dev/null 2>&1; then
    systemctl --user disable --now action-hub.service 2>/dev/null || true
fi

rm -f "$UNIT_DIR/action-hub.service"
rm -f "$DATA_DIR/action_hub_desktop.py" "$DATA_DIR/README.md"
rmdir "$DATA_DIR" 2>/dev/null || true

if command -v systemctl >/dev/null 2>&1; then
    systemctl --user daemon-reload 2>/dev/null || true
    systemctl --user reset-failed action-hub.service 2>/dev/null || true
fi

echo "Đã gỡ service và client."
if [ "$PURGE" -eq 1 ]; then
    rm -rf "$CONFIG_DIR" "$STATE_DIR"
    echo "Đã xoá cả config (gồm APP_TOKEN) và state dedupe."
else
    echo "Giữ lại config tại $CONFIG_DIR (chứa APP_TOKEN) và state tại $STATE_DIR."
    echo "Muốn xoá hẳn: $0 --purge"
fi

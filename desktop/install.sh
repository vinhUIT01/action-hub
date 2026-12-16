#!/bin/sh
# Cài Action Hub desktop client (GNOME) cho user hiện tại. Idempotent:
# chạy lại để cập nhật client/unit; config và state dedupe được giữ nguyên.
# Token không bao giờ được in ra; nhập qua --setup (getpass, không hiện).
set -eu
umask 077

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
DATA_DIR="$HOME/.local/share/action-hub"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/action-hub"
STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/action-hub"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
CONFIG_FILE="$CONFIG_DIR/config.json"

if [ -z "${HOME:-}" ]; then
    echo "Lỗi: biến HOME chưa đặt." >&2
    exit 1
fi

# --- kiểm tra điều kiện -----------------------------------------------------
if ! command -v python3 >/dev/null 2>&1; then
    echo "Lỗi: không thấy python3. Cài Python 3 rồi chạy lại." >&2
    exit 1
fi
if [ ! -x /usr/bin/python3 ]; then
    echo "Cảnh báo: unit systemd dùng /usr/bin/python3 nhưng máy này không có;" >&2
    echo "         python3 hiện ở: $(command -v python3)" >&2
    echo "         Sửa ExecStart trong $UNIT_DIR/action-hub.service sau khi cài." >&2
fi
if ! command -v notify-send >/dev/null 2>&1; then
    echo "Cảnh báo: không thấy notify-send, thông báo GNOME sẽ không hiện" >&2
    echo "         (client vẫn ACK và ghi log). Cài thêm gói:" >&2
    echo "           Debian/Ubuntu: sudo apt install libnotify-bin" >&2
    echo "           Fedora:        sudo dnf install libnotify" >&2
    echo "           Arch:          sudo pacman -S libnotify" >&2
fi
if ! command -v systemctl >/dev/null 2>&1; then
    echo "Lỗi: không thấy systemctl (cần systemd user session)." >&2
    exit 1
fi

# --- copy file ---------------------------------------------------------------
mkdir -p "$DATA_DIR" "$UNIT_DIR" "$CONFIG_DIR" "$STATE_DIR"
chmod 700 "$CONFIG_DIR" "$STATE_DIR"
install -m 0755 "$SCRIPT_DIR/action_hub_desktop.py" "$DATA_DIR/action_hub_desktop.py"
install -m 0644 "$SCRIPT_DIR/action-hub.service" "$UNIT_DIR/action-hub.service"
if [ -f "$SCRIPT_DIR/README.md" ]; then
    install -m 0644 "$SCRIPT_DIR/README.md" "$DATA_DIR/README.md"
fi
echo "Đã cài client vào $DATA_DIR"
echo "Đã cài unit vào $UNIT_DIR/action-hub.service"

# --- setup nếu chưa có config -------------------------------------------------
# APP_TOKEN: 64 ký tự A-Za-z0-9-_ (cùng token app Android, không phải
# RELAY_TOKEN). --setup hỏi bằng getpass nên token không hiện/lọt lịch sử shell.
if [ ! -f "$CONFIG_FILE" ]; then
    if [ -t 0 ]; then
        echo "Chưa có config; chạy setup (token nhập ẩn, không hiện ký tự):"
        python3 "$DATA_DIR/action_hub_desktop.py" --setup
    else
        echo "Chưa có config và stdin không phải terminal nên bỏ qua setup."
        echo "Chạy tay: python3 $DATA_DIR/action_hub_desktop.py --setup"
        systemctl --user daemon-reload
        systemctl --user enable action-hub.service
        echo "Service đã enable nhưng chưa start; setup xong chạy:"
        echo "  systemctl --user start action-hub.service"
        exit 0
    fi
fi

# --- bật service ---------------------------------------------------------------
# restart (không chỉ start) để bản client vừa copy được nạp khi cài lại.
systemctl --user daemon-reload
systemctl --user enable action-hub.service
systemctl --user restart action-hub.service

echo "Xong. Kiểm tra:"
echo "  systemctl --user status action-hub.service"
echo "  journalctl --user -u action-hub.service -f"
echo "  python3 $DATA_DIR/action_hub_desktop.py --test-notify approval"

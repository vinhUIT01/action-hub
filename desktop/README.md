# Action Hub desktop client (GNOME)

Client native cho desktop GNOME: giữ một kết nối WebSocket tới Muse ACTION
hub (Cloudflare Worker), hiện thông báo qua `notify-send` (libnotify/GNOME
Shell) và ACK về hub sau khi hiện. Cùng một chuông với app Android và Web
Push: `approval` / `manual` / `decision` là việc cần anh xử lý, `info` /
`test` là thông tin thường.

- **Chỉ thư viện chuẩn Python 3** — không pip, không thư viện websocket
  ngoài. RFC 6455 tự cài (handshake + verify `Sec-WebSocket-Accept`, frame
  client có mask, fragmentation, ping/pong/close, độ dài 16/64-bit), TLS
  verify hostname bằng `ssl.create_default_context`.
- **Model-agnostic**: hub là HTTP JSON/WebSocket thuần, client không khoá
  vào model hay vendor nào; agent/script nào gửi alert đúng protocol đều
  reo được chuông này.
- Chạy nền bằng systemd user service, tự reconnect backoff 1s → 60s
  (có jitter, reset sau `hello-ok`), ping `__ping` mỗi 120s, quá 15s
  không có pong/frame nào thì ngắt nối lại.
- Dedupe theo `id` (lưu 500 id gần nhất + `last_alert_ts` để hello
  `since` nhận replay phần đã lỡ, tối đa 1 giờ phía hub). Alert trùng
  không hiện lại nhưng vẫn ACK lại, phòng ACK đầu bị mất khi rớt mạng.
- Token không bao giờ nằm trong argv, log hay nội dung thông báo.

| Kind | Urgency GNOME | Tự hết hạn | Ý nghĩa |
|---|---|---|---|
| `approval` | `critical` | không (0) | Cần anh duyệt |
| `manual` | `normal` | 15s | Cần anh làm tay |
| `decision` | `normal` | 15s | Cần anh chọn |
| `info` | `low` | 5s | Thông tin |
| `test` | `low` | 5s | Kiểm tra chuông |

## Cài đặt (một lệnh)

Cần: Python 3, `notify-send` (Debian/Ubuntu: `sudo apt install
libnotify-bin`; Fedora: `sudo dnf install libnotify`; Arch: `sudo pacman
-S libnotify`), systemd user session.

```bash
cd ~/workspace/action-hub/desktop && ./install.sh
```

`install.sh` idempotent (chạy lại để cập nhật, giữ nguyên config/state):

1. Kiểm tra `python3` + `notify-send` (thiếu `notify-send` thì cảnh báo
   và cài tiếp — client vẫn ACK/ghi log nhưng không hiện banner).
2. Copy client vào `~/.local/share/action-hub/`, unit vào
   `~/.config/systemd/user/action-hub.service`, tạo thư mục config/state
   với quyền 700.
3. Nếu chưa có config và đang chạy trong terminal: chạy `--setup` hỏi
   hub URL, tên thiết bị và token (xem mục dưới). Nếu chạy non-interactive
   thì chỉ enable service, anh chạy setup tay rồi start.
4. `systemctl --user daemon-reload`, enable và restart service.

## Setup token

> **APP_TOKEN: 64 ký tự `A-Za-z0-9-_`** — cùng token app Android đang
> dùng, **không phải** `RELAY_TOKEN` (token đó chỉ để gửi alert). Lấy từ
> password manager, dán vào prompt ẩn (getpass, không hiện ký tự, không
> lọt lịch sử shell). Đừng dán token vào chat/file/argv.

```bash
python3 ~/.local/share/action-hub/action_hub_desktop.py --setup
```

- Hub URL mặc định: `https://muse-action-hub.dynu-eift9.workers.dev`
  (Enter để giữ).
- Tên thiết bị mặc định `<hostname>-desktop`; đặt tên dễ nhận diện ACK,
  vd `zen-desktop`.
- `device_id` tự sinh ngẫu nhiên và giữ ổn định qua các lần setup lại.
  Đừng dùng chung `device_id` với điện thoại: hub đóng socket cũ khi cùng
  `deviceId` nối lại, hai máy sẽ đá nhau.
- Config lưu tại `~/.config/action-hub/config.json` (chmod 600; tôn trọng
  `XDG_CONFIG_HOME`/`XDG_STATE_HOME` nếu đã đặt). Sửa token trong file
  xong không cần restart: client nạp lại config mỗi lần reconnect, tối đa
  một chu kỳ backoff (≤60s) là tự hồi phục.
- Kiểm tra config mà không lộ token:

```bash
python3 ~/.local/share/action-hub/action_hub_desktop.py --check-config
```

## Kiểm tra

1. **Thông báo local** (không cần hub/config) — thử từng mức:

```bash
python3 ~/.local/share/action-hub/action_hub_desktop.py --test-notify approval
python3 ~/.local/share/action-hub/action_hub_desktop.py --test-notify info
```

2. **Service + log:**

```bash
systemctl --user status action-hub.service
journalctl --user -u action-hub.service -f
```

Log đúng khi thấy `connected; hub will replay N alert(s)`.

3. **Alert thật qua hub** (gửi bằng CLI, dùng `RELAY_TOKEN` — nhập ẩn để
   không lọt lịch sử shell; hoặc để Muse gửi bằng `--vault`):

```bash
cd ~/workspace/action-hub
read -s ACTION_HUB_TOKEN && export ACTION_HUB_TOKEN && echo
ACTION_HUB_URL=https://muse-action-hub.dynu-eift9.workers.dev \
  python3 cli/alert_hub.py --kind test --message "Test chuông desktop GNOME"
unset ACTION_HUB_TOKEN
```

Banner hiện trên GNOME và log service có dòng `alert id=... kind=test
shown; acking` rồi `ack confirmed` là đạt. Gửi lại cùng `--id` để kiểm
tra dedupe: lần hai log `duplicate, not re-shown`, không hiện banner mới.

## GNOME: Không làm phiền (DND) và cài đặt thông báo

- Theo hành vi GNOME Shell hiện tại, thông báo urgency `critical`
  (`approval`) **vẫn hiện banner khi bật Do Not Disturb** và không tự hết
  hạn, phải tự đóng. `manual`/`decision`/`info`/`test` bị DND giữ lại
  trong danh sách thông báo (mở lịch/thông báo ở thanh trên để xem).
  Bản GNOME khác nhau có thể khác chi tiết — kiểm chứng trên máy anh
  bằng cách bật DND rồi chạy `--test-notify approval` và
  `--test-notify manual`.
- Sau thông báo đầu tiên, mục **Muse ACTION** xuất hiện trong
  Settings → Notifications: chỉnh được banner, âm thanh và hiện trên màn
  hình khoá. Nội dung alert vốn tối thiểu (nhãn việc, không secret),
  nhưng nếu không muốn lộ cả nhãn trên màn hình khoá thì tắt
  "Lock Screen Notifications" cho app này.
- `--expire-time` là yêu cầu gửi cho GNOME Shell; Shell có thể tự quyết
  thời gian hiện banner theo urgency/cài đặt của anh.

## Xử lý sự cố

Xem log trước: `journalctl --user -u action-hub.service -n 100`

| Triệu chứng trong log | Nguyên nhân / cách sửa |
|---|---|
| `hub rejected APP_TOKEN (HTTP 401)` | Token sai — thường là dán nhầm `RELAY_TOKEN`. Chạy lại `--setup` với `APP_TOKEN` 64 ký tự `A-Za-z0-9-_`. |
| `config not found ... (run --setup)` | Chưa setup. Chạy `--setup`; service tự hồi phục sau ≤60s. |
| `notify-send not found` | Cài `libnotify-bin`/`libnotify` (lệnh ở mục Cài đặt). Alert vẫn được ACK trong lúc thiếu, nên alert cũ sẽ không hiện lại sau khi cài. |
| `connection error: ...` lặp lại, `reconnecting in Xs` tăng dần tới ~60s | Mất mạng/hub không tới được. Client tự nối lại và nhận replay alert trong 1 giờ; kiểm tra mạng và `https://muse-action-hub.dynu-eift9.workers.dev/health`. |
| `no pong within 15s; reconnecting` | Đường truyền treo nửa chừng (đổi mạng, sleep/resume). Đây là cơ chế tự hồi phục, chỉ đáng lo nếu lặp liên tục khi mạng ổn. |
| Kết nối rồi rớt ngay, điện thoại cũng rớt | Trùng `device_id` với máy khác. Chạy `--setup` trên máy này không đổi id cũ; muốn sinh id mới thì xoá dòng `device_id` trong config rồi restart service. |
| `another action-hub desktop client is already running` | Đã có instance chạy (thường là service). Đừng chạy tay song song; xem `systemctl --user status action-hub.service`. |
| Banner không hiện nhưng log `shown; acking` | DND đang bật (trừ `approval`), hoặc Settings → Notifications → Muse ACTION đang tắt banner. Thử `--test-notify approval`. |
| Service không start, `status=203/EXEC` | `/usr/bin/python3` không tồn tại trên máy này. Sửa `ExecStart` trong `~/.config/systemd/user/action-hub.service` theo `command -v python3`, rồi `systemctl --user daemon-reload && systemctl --user restart action-hub.service`. |

Lệnh quản lý service:

```bash
systemctl --user restart action-hub.service   # khởi động lại
systemctl --user stop action-hub.service      # dừng tạm
systemctl --user disable --now action-hub.service  # tắt hẳn
```

## Gỡ cài đặt

```bash
cd ~/workspace/action-hub/desktop && ./uninstall.sh
```

Mặc định gỡ service + client nhưng **giữ** config (chứa `APP_TOKEN`) và
state dedupe để cài lại không phải nhập token. Xoá hẳn cả hai:

```bash
./uninstall.sh --purge
```

## File và dữ liệu

| Đường dẫn | Nội dung |
|---|---|
| `action_hub_desktop.py` | Client (setup/check/test-notify/vòng kết nối) |
| `action-hub.service` | systemd user unit (`Restart=on-failure`, `RestartSec=5`, `After=graphical-session.target`, `WantedBy=default.target`) |
| `install.sh` / `uninstall.sh` | Cài/gỡ idempotent cho user hiện tại |
| `test_desktop.py` | Unit test + integration loopback (hub giả) |
| `~/.config/action-hub/config.json` | `hub_url`, `app_token`, `device`, `device_id` (600) |
| `~/.local/state/action-hub/seen.json` | Id đã hiện (trần 500) + `last_alert_ts` (600, ghi nguyên tử) |
| `~/.local/state/action-hub/client.lock` | Khoá một-instance |

Chạy test (không nối hub thật, không cần GNOME):

```bash
cd ~/workspace/action-hub/desktop && python3 -m unittest test_desktop -v
```

## Bảo mật / giới hạn

- Token chỉ nằm trong config 600 và header `Authorization: Bearer` qua
  TLS có verify hostname. Hub URL `http://` chỉ được chấp nhận cho
  loopback (test local); còn lại bắt buộc `https://`.
- ACK gửi qua websocket; nếu gửi thất bại thì fallback `POST /ack`
  (Bearer `APP_TOKEN`, `channel: "websocket"`) rồi mới reconnect.
- Nếu `notify-send` thiếu/lỗi, client vẫn ACK và ghi log — đánh đổi có
  chủ đích: không ACK sẽ làm hub replay và hiện lại mãi, còn banner mất
  thì đã có log + alert vẫn còn trong Muse để xem.
- Chưa kiểm chứng trên hub thật/GNOME thật trong lúc viết client này:
  phần đã test là unit test + hub giả loopback (handshake, hello, alert
  phân mảnh, ping/pong, ACK, 401). Lần chạy đầu trên máy anh, làm theo
  mục Kiểm tra ở trên.

# alert_hub.py — CLI gửi ACTION alert

Gửi alert tới Muse ACTION hub (xem `../worker/README.md`). Python thư viện
chuẩn, không dependency, model-agnostic: agent/script nào cũng gọi được.

## Cách dùng

```bash
export ACTION_HUB_URL="https://muse-action-hub.<account>.workers.dev"
export ACTION_HUB_TOKEN="<RELAY_TOKEN>"   # hoặc --token-env / --vault

python3 alert_hub.py --kind approval --message "Cần duyệt deploy"
python3 alert_hub.py --kind manual --message "Cần cắm cáp" --click https://muse.ai
python3 alert_hub.py --kind test --message "thử chuông" --dry-run
```

Kết quả in JSON an toàn, ví dụ:

```json
{"ok": true, "id": "…", "kind": "approval", "channels": {"webpush": […], "websocket": {"clients": 1, "sent": 1, "queued": true}}, "ts": …, "attempts": 1}
```

Exit code: `0` khi hub nhận/queue, `1` khi gửi fail, `2` khi input sai.
Token không bao giờ được in ra.

## Tham số

| Tham số | Mặc định | Ý nghĩa |
|---|---|---|
| `--kind` | `manual` | `approval` \| `manual` \| `decision` \| `test` \| `info` |
| `--message` | (bắt buộc) | ≤500 ký tự, không chứa secret |
| `--click` | `https://muse.ai` | https, không query string |
| `--id` | tự sinh UUID | Retry giữ nguyên `id` để hub/app dedupe |
| `--hub-url` | env `ACTION_HUB_URL` | https (http chỉ cho localhost để test) |
| `--token-env NAME` | — | Đọc RELAY_TOKEN từ biến môi trường `NAME` (BYO) |
| `--vault` | — | Token từ Muse Secure Vault, connector placeholder `custom.action-hub` (cần đăng ký connector này khi deploy hub; token thật không xuất hiện trong tiến trình) |
| `--dry-run` | — | In payload sẽ gửi, không gửi, không cần token |
| `--timeout` | `15` | Giây chờ mỗi lần gửi |
| `--retries` | `2` | Retry thêm khi 429/5xx/lỗi mạng, cùng `id`; 4xx không retry |
| `--retry-delay` | `1.0` | Giây chờ trước retry đầu, gấp đôi mỗi lần sau |

Thứ tự nguồn token: `--vault` > `--token-env` > env `ACTION_HUB_TOKEN`.

## Test

```bash
python3 cli/test_alert_hub.py -v
```

Stub hub chạy local bằng `http.server`: dry-run, gửi thành công + header
auth, retry giữ nguyên `id`, không retry 401, kind/message/click sai,
`--token-env`, thiếu token/URL, bắt buộc https. Chế độ `--vault` chưa test
được ở đây vì cần connector `custom.action-hub` đăng ký trong Secure Vault
và hub đã deploy.

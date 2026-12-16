# Muse ACTION Hub — chuông approval/manual/decision hai đường

Thay dần kênh ntfy.sh (quota free tính theo IP egress dùng chung của Cloudflare
Worker, đã gặp 429/522 ngày 16/12/2026) bằng hub tự chủ, vẫn giữ ntfy chạy
song song trong giai đoạn chuyển đổi. Không dùng Telegram.

## Kiến trúc

```
CLI/agent bất kỳ ──POST /alert (Bearer RELAY_TOKEN)──► Cloudflare Worker hub
                                                          ├─ Web Push VAPID ─► Zen desktop (Mozilla Autopush)
                                                          │                  └► Chrome Android PWA (FCM)
                                                          └─ Durable Object websocket ─► app ActionHub trên POCO F5
                                                                                          (foreground service, không qua Google)
```

- Cùng một `id` cho mọi kênh; thiết bị khử trùng theo `id` (app Android và
  service worker PWA đều lưu 200 id gần nhất), đường tới sau tự bỏ qua.
- Mỗi kênh ACK về hub (`POST /ack` hoặc qua websocket); `GET /acks?id=...`
  cho biết kênh nào đã hiện, lúc nào — dùng để đo độ trễ thật.
- Durable Object giữ 50 alert gần nhất (TTL 1 giờ): app mất kết nối rồi nối
  lại trong 1 giờ sẽ nhận replay, dedupe phía app chặn hiện trùng.
- Payload tối thiểu, không secret trong tin; Web Push mã hoá đầu-cuối
  aes128gcm nên push service không đọc được nội dung.
- Giao diện HTTP JSON thuần, model-agnostic: agent/công cụ nào cũng gọi được
  bằng curl, không khoá vào một model hay vendor.

## Thành phần

| Thư mục | Nội dung |
|---|---|
| `worker/` | Cloudflare Worker: `/alert`, `/subscribe`, `/ack`, `/acks`, `/ws` (Durable Object `Hub`, hibernation), trang đăng ký PWA + service worker + manifest. Xem `worker/README.md`. |
| `android/` | App companion native Java (`app.actionhub`): foreground service giữ websocket (RFC 6455 tự viết, không thư viện ngoài), dedupe, ACK, mức thông báo theo loại chỉnh trong app (kêu to/chỉ rung/lặng lẽ không popup/tắt; mặc định test+info lặng lẽ). Xem `android/README.md`. |
| `cli/` | `alert_hub.py`: gửi alert tới hub, cùng kinds với `alert.py` cũ, có `--dry-run`, retry giữ nguyên `id`. Xem `cli/README.md`. |

## Đã kiểm chứng local (16/12/2026)

- `node worker/test.mjs` — PASS: vector RFC 8291 khớp byte-for-byte, chữ ký
  VAPID verify được, endpoint allowlist, auth, fan-out Web Push + websocket
  queue, ACK/`/acks`, dedupe id, validation.
- `python3 cli/test_alert_hub.py` — 9 tests OK (dry-run, retry cùng id,
  không lộ token, validation).
- `android/check.sh` — 92 tests PASS + audit manifest/quyền/secret + verify
  chữ ký APK. Gồm test codec websocket (vector RFC 6455 §5.7), dedupe,
  backoff, và test tích hợp TLS loopback với hub giả (handshake, hello,
  alert phân mảnh, ping/pong, ACK). APK 45.811 byte (sau Neon review 16/12),
  SHA-256 `ad2bd12f44cb25b05d8df53401fa09d92fd9c61f3e14b9366f0f71d4d8153953`.

Chưa kiểm chứng: Durable Object hibernation thật trên Cloudflare, Web Push
thật tới FCM/Mozilla, hành vi trên POCO F5/HyperOS (bị giết nền, Doze, pin).
Đó là phần test trên thiết bị thật ở mục dưới.

## Việc thủ công còn lại (theo thứ tự)

### 1. Cloudflare (làm một lần, khoảng 10 phút)

1. Tạo KV namespace, bind tên `SUBSCRIPTIONS` vào Worker `muse-action-hub`
   (dùng `worker/wrangler.toml.example` làm mẫu, hoặc tạo Worker trong
   dashboard rồi dán `worker/worker.js`).
2. Bind Durable Object: binding name `HUB`, class `Hub`, migration
   `new_sqlite_classes = ["Hub"]` (Workers Free hỗ trợ SQLite DO).
3. Sinh cặp khoá VAPID P-256; đặt var `VAPID_PUBLIC_KEY`, `VAPID_SUBJECT`
   (mailto: hoặc URL https), secret `VAPID_PRIVATE_KEY`.
4. Tạo hai token ngẫu nhiên dài (64 ký tự), khác nhau: secret `RELAY_TOKEN`
   (CLI + trang đăng ký PWA dùng) và secret `APP_TOKEN` (app Android dùng).
   Lưu cả hai vào password manager; nhập `RELAY_TOKEN` thêm vào Secure Vault
   nếu muốn CLI dùng `--vault`. Không dán token vào chat/file.
5. Deploy, mở `https://<hub>/health` kiểm tra bindings đủ.

### 2. Đăng ký Web Push

1. Trên Zen desktop: mở `https://<hub>/`, nhập relay token + tên thiết bị,
   bấm bật thông báo, cho phép notification. Ghim tab hoặc cài PWA nếu muốn.
   Token + tên thiết bị được lưu trong `localStorage` của profile trình
   duyệt đó nên lần sau mở trang là tự đăng ký lại (khi quyền thông báo đã
   granted), khỏi nhập token lại. Nút “Xoá token đã lưu” trên trang xoá
   token khỏi trình duyệt.
2. Trên POCO F5: mở cùng trang bằng Chrome, đăng ký tương tự, Add to Home
   screen để thành PWA.

### 3. App Android

1. Cài `android/ActionHub.apk` lên POCO F5.
2. Mở app, nhập hub URL (`https://<hub>`) + `APP_TOKEN`, bật service.
3. Cấp quyền thông báo; bấm nút miễn tối ưu pin trong app; trên HyperOS bật
   thêm Autostart, Battery = No restrictions, khoá app trong Recent Apps.
4. Kiểm tra thông báo thường trực hiện "đã kết nối".

### 4. Gửi test

```bash
ACTION_HUB_URL=https://<hub> ACTION_HUB_TOKEN=<relay-token> \
  python3 cli/alert_hub.py --kind test --message "Test ACTION hub"
```

## Kế hoạch test độ trễ / độ tin cậy

Đo bằng ACK: CLI in `id` + giờ gửi; `GET /acks?id=<id>` (Bearer relay token)
cho giờ hiện của từng kênh. Chênh lệch đồng hồ điện thoại/desktop cần ghi nhận
khi so sánh tuyệt đối; so sánh tương đối giữa hai kênh trên cùng thiết bị thì
không bị ảnh hưởng.

1. **Baseline:** màn hình bật, gửi 20 tin cách nhau 10 giây trên Wi-Fi và 4G,
   tính p50/p95 từng kênh, tỉ lệ nhận, số tin trùng bị dedupe chặn.
2. **Doze sâu:** tắt màn hình, để máy nghỉ 30 phút không sạc (hoặc ép Doze
   qua ADB `dumpsys deviceidle force-idle` nếu muốn nhanh), gửi 10 tin cách
   nhau 3 phút; ghi kênh nào tới trước, tin nào trễ quá 5 giây/mất.
3. **HyperOS kill test:** vuốt đóng app + Chrome khỏi Recent Apps, nghỉ
   30 phút, gửi 1 tin approval; kiểm tra websocket có tự nối lại không,
   Web Push có đỡ được không, replay có hiện trùng không.
4. **Mất mạng:** bật chế độ máy bay 10 phút, gửi tin, tắt chế độ máy bay;
   kiểm tra replay trong TTL 1 giờ và dedupe.
5. **Desktop:** Zen đang mở / Zen đóng hẳn / Zen mở nhưng tab hub đóng.

### Tiêu chí đạt (Neon review 16/12/2026)

- **Shadow run 5–7 ngày:** gửi song song hub + ntfy cho mọi approval, so
  ACK từng kênh; không tắt ntfy trước khi hết giai đoạn này.
- **Độ trễ:** p95 websocket ≤ 2 giây khi máy thức/Wi-Fi; p95 kênh nhanh
  nhất (websocket hoặc Web Push) ≤ 10 giây trong Doze sâu; không tin
  approval nào mất hẳn (replay trong 1 giờ phải đỡ được).
- **Pin:** app ăn ≤ 3%/ngày trên Wi-Fi (đo theo mục dưới).
- **Sống sót:** foreground service sống liên tục ≥ 72 giờ không cần mở lại
  app thủ công (watchdog + reconnect tự phục hồi sau đổi mạng/reboot).
- **Tắt ntfy dự phòng chỉ khi** cả bốn tiêu chí trên đạt trong shadow run;
  nếu một tiêu chí trượt, giữ ntfy và sửa nguyên nhân trước.

## Kế hoạch đo pin

- Ghi % pin + thời gian dùng app trong Settings > Battery trước khi bật app,
  sau 24 giờ chạy service trên Wi-Fi, và sau 24 giờ chủ yếu 4G.
- Kỳ vọng tham chiếu: ntfy instant delivery khoảng 0–1%/17 giờ theo FAQ của
  họ; FairEmail/Tuta cùng mô hình foreground service. Nếu app ăn pin bất
  thường (>3%/ngày trên Wi-Fi), kiểm tra vòng reconnect (log trạng thái trong
  app) trước khi kết luận do websocket.
- So sánh thêm một ngày tắt service nhưng giữ Web Push để tách chi phí nền.

## Bảo mật / giới hạn

- Token chỉ nằm trong Cloudflare secrets, Secure Vault/password manager,
  AndroidKeyStore trên điện thoại và `localStorage` của profile trình duyệt
  đã đăng ký Web Push (để khỏi nhập lại + tự đăng ký lại khi mở trang);
  không hardcode ở đâu trong repo này. Ai dùng được profile trình duyệt đó
  đều đọc được token đã lưu — máy/profile dùng chung thì bấm “Xoá token đã
  lưu” trên trang đăng ký sau khi dùng.
- `/ws` ưu tiên header `Authorization`; `?token=` chỉ là fallback cho browser
  và có thể lộ qua log — app Android dùng header.
- Web Push Android vẫn qua FCM: đường websocket mới là đường độc lập Google;
  hai đường đỡ nhau khi một đường chết âm thầm.
- App dùng foreground service type `remoteMessaging` (lý do trong
  `android/README.md`); HyperOS vẫn cần cấp quyền thủ công như trên.

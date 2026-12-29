# Muse ACTION hub — Worker

Hub thông báo ACTION chạy trên Cloudflare Worker. Một alert được fan-out
song song tới **Web Push** (PWA trên điện thoại/máy tính) và **companion app**
qua WebSocket (Durable Object `Hub`, hibernation). Alert được lưu 50 cái gần
nhất trong 1 giờ để app reconnect nhận lại phần đã lỡ (replay).

API là HTTP JSON thuần, model-agnostic: bất kỳ agent/script nào có
`RELAY_TOKEN` đều gửi được, không phụ thuộc model hay vendor AI nào.
Alert là **chuông báo**, không phải kênh dữ liệu: message ngắn (≤500 ký tự),
không chứa secret, không chứa link có token.

## Endpoint

| Method | Đường dẫn | Auth | Mô tả |
|---|---|---|---|
| GET | `/` | — | Trang PWA đăng ký Web Push |
| GET | `/sw.js` | — | Service worker (dedupe theo `id`, ACK khi hiện) |
| GET | `/manifest.webmanifest` | — | PWA manifest (`Muse ACTION`) |
| GET | `/icon.svg` | — | Icon |
| GET | `/vapid-public-key` | — | `{ publicKey }` |
| GET | `/health` | — | `{ ok, ts, bindings: {…boolean} }` (chỉ boolean, không lộ giá trị) |
| GET | `/ws` | `APP_TOKEN` | WebSocket companion app (xem dưới) |
| POST | `/subscribe` | `RELAY_TOKEN` | `{ subscription, label? }` → `{ ok, id, ackToken }` |
| POST | `/unsubscribe` | `RELAY_TOKEN` | `{ endpoint }` |
| POST | `/alert` | `RELAY_TOKEN` | Gửi alert (xem dưới) |
| POST | `/ack` | `APP_TOKEN` hoặc `RELAY_TOKEN` hoặc `ackToken` | Ghi nhận đã hiện |
| GET | `/acks?id=<id>` | `RELAY_TOKEN` | Danh sách ACK của một alert |

Auth là `Authorization: Bearer <token>`, so sánh timing-safe.

## POST /alert

```json
{ "kind": "approval", "message": "Cần duyệt deploy", "click": "https://muse.ai", "id": "optional-id" }
```

- `kind`: `approval` | `manual` | `decision` | `test` | `info`.
  Ba kind đầu là ACTION: Web Push `Urgency: high`, `TTL: 300`,
  `requireInteraction: true`. `info` là `normal`/TTL 3600, không giữ notification.
- `message`: ≤500 ký tự, bắt buộc.
- `click`: https, **không query string** (tránh lọt token qua link).
  Mặc định `https://muse.ai`.
- `id`: tuỳ chọn, `[A-Za-z0-9][A-Za-z0-9._:-]{0,127}`. Không gửi thì server
  sinh UUID. **Retry phải dùng lại cùng `id`** — service worker dedupe theo
  `id` (notification `tag = id` + danh sách seen-ids trong Cache), companion
  app dedupe theo `id`, DO thay alert cũ cùng `id` thay vì nhân bản.

Response:

```json
{
  "ok": true,
  "id": "alert-001",
  "kind": "approval",
  "channels": {
    "webpush": [{ "id": "a1b2c3…", "status": 201, "ok": true }],
    "websocket": { "clients": 1, "sent": 1, "queued": true }
  },
  "ts": 1765500000000
}
```

`ok` = có kênh nào nhận **hoặc** alert đã queue trong DO (`queued: true` kể
cả khi 0 app đang kết nối — app reconnect trong 1h sẽ nhận replay).
Cả hai kênh đều fail → HTTP 502, `ok: false`. Subscription trả 404/410 bị
xoá khỏi KV. Endpoint push chỉ chấp nhận allowlist
(`fcm.googleapis.com`, `updates.push.services.mozilla.com`,
`web.push.apple.com`, `*.notify.windows.com`) để chặn SSRF qua subscription giả.

Ví dụ curl (token lấy từ biến môi trường của anh, không ghi vào lệnh):

```bash
curl -sS -X POST "$ACTION_HUB_URL/alert" \
  -H "Authorization: Bearer $RELAY_TOKEN" \
  -H 'content-type: application/json' \
  -d '{"kind":"approval","message":"Cần duyệt deploy"}'
```

## WebSocket companion app (`GET /ws`)

Auth `APP_TOKEN`: **ưu tiên header** `Authorization: Bearer …` (Android
client dùng OkHttp set header được). `?token=` chỉ là fallback cho client
không set được header (WebSocket API của trình duyệt) — token trên URL dễ
lọt vào log, app thật không nên dùng.

Giao thức JSON text frame:

- Client → `{ "type": "hello", "device": "poco-f5", "deviceId": "poco-f5", "since": 0 }`
  Server → `{ "type": "hello-ok", "device": …, "ts": …, "replayCount": n }`
  rồi từng alert đã lỡ: `{ "type": "alert", "id", "kind", "title", "body",
  "url", "ts", "requireInteraction", "replay": true }`.
- Alert mới: cùng shape, không có `replay`.
- Client → `{ "type": "ack", "id", "device", "shownAt", "latencyMs"? }`
  Server → `{ "type": "ack-ok", "id" }`. ACK ghi vào KV giống `POST /ack`.
- Keepalive: gửi text frame `__ping` → runtime tự trả `__pong` (auto-response,
  không đánh thức DO). Gửi `{ "type": "ping" }` → `{ "type": "pong", "ts" }`.

Khi kết nối lại, đặt `since` bằng `ts` lớn nhất của các **alert WebSocket**
đã xử lý. Bỏ qua `since` hoặc đặt bằng 0 để nhận toàn bộ hàng đợi. Hub gửi
lại các alert có `ts > since` theo thứ tự cũ đến mới (tối đa 50 alert trong
1 giờ). Client vẫn lọc trùng theo `id`.

Hub dùng `ts` (mili giây Unix) làm số thứ tự. Nếu đồng hồ lùi hoặc hai alert
đến cùng mili giây, Hub đặt `ts` của ID mới bằng `ts` lớn nhất trong hàng
đợi cộng 1. Retry ID còn trong hàng đợi giữ nguyên `ts` và vị trí. Vì vậy
`ts` trên WebSocket có thể khác thời gian gửi ban đầu của Web Push và
`POST /alert`. Không dùng các giá trị đó hoặc `hello-ok.ts` làm `since`.

DO dùng WebSocket Hibernation API (`ctx.acceptWebSocket`) nên idle không tốn
RAM chạy liên tục.

## ACK

`POST /ack` body `{ id, channel: "webpush"|"websocket", device?, shownAt?,
latencyMs? }`. Ghi KV `ack:<id>:<channel>:<device-hash>` TTL 7 ngày, kèm
`receivedAt`. `GET /acks?id=…` (RELAY_TOKEN) trả danh sách.

Service worker không giữ token dùng chung. Lúc `POST /subscribe`, server cấp
**`ackToken`** riêng cho subscription đó; trang đăng ký truyền nó cho SW qua
`postMessage`, SW lưu trong Cache và dùng để ACK khi notification hiện.
Server tra `ackidx:<sha256(ackToken)>` rồi đối chiếu timing-safe với token
trong subscription record. Subscribe lại cùng endpoint sẽ xoay ackToken;
unsubscribe hoặc push 404/410 xoá cả index.

## Trang đăng ký PWA (`GET /`)

Relay token + tên thiết bị được lưu trong `localStorage` của riêng profile
trình duyệt đó (khoá `museActionRelayToken` / `museActionDevice`), điền sẵn
khi mở lại trang; lưu khi sửa ô nhập và sau khi đăng ký thành công. Nếu
quyền thông báo đã `granted` và có token đã lưu, mở trang sẽ **tự đăng ký
lại** (đăng ký service worker, lấy/tạo subscription, `POST /subscribe`,
truyền `ackToken` cho SW) không cần bấm nút; quyền `default`/`denied` hoặc
chưa có token thì trang không tự làm gì và không tự xin quyền. Bấm “Tắt đăng
ký” vẫn giữ token đã lưu nhưng tắt auto-resubscribe cho tới khi bấm “Bật
thông báo” lại; chỉ nút **“Xoá token đã lưu”** mới xoá token khỏi trình
duyệt. Lưu ý bảo mật: ai dùng được profile trình duyệt đó đều đọc được
token đã lưu — máy/profile dùng chung thì xoá token sau khi dùng. Mô hình
auth không đổi: `/subscribe`, `/unsubscribe`, `/alert` vẫn Bearer
`RELAY_TOKEN`.

## Cấu hình / deploy (chưa deploy ở part 1)

Xem `wrangler.toml.example`: vars `VAPID_PUBLIC_KEY`, `VAPID_SUBJECT`;
secrets `VAPID_PRIVATE_KEY`, `RELAY_TOKEN`, `APP_TOKEN` (nạp bằng
`wrangler secret put`, không hardcode); KV binding `SUBSCRIPTIONS`;
Durable Object binding `HUB` → class `Hub` với migration
`new_sqlite_classes = ["Hub"]`.

## Test

```bash
node worker/test.mjs
```

Test gồm RFC 8291 known-answer vector, verify chữ ký VAPID, allowlist,
auth fail, fan-out + queue, ACK/acks, dedupe `id` passthrough, validation,
static routes. Fake KV/DO/push fetch được stub qua binding giả và test hook
`env.__fetchPush` (chỉ tồn tại trong test Node; Wrangler không set được
function vào env nên production không có hook này).

**Chưa test được trong Node:** Durable Object hibernation thật
(`WebSocketPair`, `ctx.acceptWebSocket`, auto-response ping/pong, replay qua
socket thật) và Web Push thật tới FCM/Mozilla/Apple — cần deploy thử hoặc
`wrangler dev` với app/PWA thật.

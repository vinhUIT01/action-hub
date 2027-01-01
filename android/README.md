# ACTION Hub — app Android đồng hành

App native Java nhỏ (không Gradle, không thư viện bên thứ ba) giữ **một kết nối
websocket** tới hub Cloudflare Worker (Durable Object) của Morton để nhận cảnh
báo `approval | manual | decision | test | info` tức thì, **không qua
Google/FCM**. Cùng một cảnh báo có thể đến thêm qua Web Push; app
chống trùng theo `id` và ACK ngược về hub.

Máy đích: POCO F5, HyperOS, Android 15. minSdk 29, targetSdk 34, Java 17.
Package: `app.actionhub`.

## Kiến trúc

```
HubService (foreground service, remoteMessaging)
  └─ thread "hub-ws": vòng lặp connect → hello → readLoop → backoff/reconnect
       ├─ WsClient: websocket client tự viết trên SSLSocket (RFC 6455)
       │    HTTP upgrade + Authorization: Bearer <APP_TOKEN>,
       │    frame có mask, fragmentation, ping/pong/close, 16/64-bit length
       ├─ thread "hub-ping": gửi text frame "__ping" (DO auto-response
       │    trả "__pong", không đánh thức DO), chu kỳ thích ứng
       │    120s Wi-Fi / 50s 4G, không pong trong 15s → đóng socket
       ├─ watchdog AlarmManager 10 phút kiểm tra lastPong
       ├─ default-network callback: đổi Wi-Fi/4G → đóng socket cũ ngay
       ├─ DedupeStore: 200 id gần nhất (TTL 7 ngày), lưu SharedPreferences
       ├─ Notifier: kênh theo mức trình bày (level_*), tag = id cảnh báo
       └─ ACK {"type":"ack",...} qua websocket; lỗi → POST /ack dự phòng
  ConnectivityManager callback: có mạng lại → cắt ngắn thời gian backoff
BootReceiver: khởi động lại sau reboot nếu đang bật
MainActivity: Tổng quan, Lịch sử và Cài đặt
```

Giao thức với hub:

- `GET wss://<hub-host>/ws`, header `Authorization: Bearer <APP_TOKEN>`.
  App nhập URL gốc `https://<hub-host>` rồi tự suy ra `wss://…/ws` và
  `POST https://…/ack`.
- Sau khi nối, app gửi `{"type":"hello","device","deviceId","since"}` —
  `since` là ts alert mới nhất đã thấy, hub chỉ replay phần mới hơn;
  kết nối mới cùng `deviceId` sẽ đóng socket cũ phía hub.
- Hub gửi `{"type":"alert","id","kind","title","body","url","ts","replay"}`
  và `{"type":"ping"}`; app trả `{"type":"pong"}`, tự ping `__ping` thích
  ứng 120s/50s, và ACK
  từng cảnh báo kèm `channel:"websocket"`, `shownAt`. Trùng `id` → không hiện
  thông báo nữa nhưng vẫn ACK với `"duplicate":true`.

Logic thuần (không phụ thuộc Android, test trên JVM): `WsFrame` (codec frame),
`Json` (parser tối thiểu cho giao thức phẳng), `DedupeStore`, `BackoffPolicy`
(1s → gấp đôi → trần 5 phút, jitter), `HubUrl`.

## Quyền (permissions) và lý do

| Quyền | Lý do |
|---|---|
| `INTERNET` | websocket + POST /ack tới hub của chính người dùng |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_REMOTE_MESSAGING` | giữ kết nối bền; xem mục dưới |
| `WAKE_LOCK` | wake lock ngắn ≤10s (thả trong finally) khi xử lý frame/ping/reconnect, không giữ lúc idle |
| `ACCESS_NETWORK_STATE` | nhận biết đổi Wi-Fi/4G + chu kỳ ping thích ứng |
| `POST_NOTIFICATIONS` | hiện cảnh báo (Android 13+) |
| `VIBRATE` | rung theo kênh/kind |
| `RECEIVE_BOOT_COMPLETED` | nối lại sau reboot nếu đang bật |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | nút xin miễn Doze để socket không bị giết khi máy ngủ |

Cố ý **không** xin: `USE_FULL_SCREEN_INTENT` (heads-up `IMPORTANCE_HIGH` là đủ), vị trí, danh bạ,
camera, mic. `allowBackup=false`, `debuggable=false`,
`usesCleartextTraffic=false` (token chỉ đi qua TLS; URL `http://` bị từ chối).

### Vì sao `remoteMessaging`

Service này tồn tại đúng để nhận tin nhắn thời gian thực qua kết nối bền —
đúng định nghĩa `remoteMessaging`, và loại này không bị giới hạn thời gian
chạy như `dataSync` (Android 15 cắt sau 6 giờ/24h). Review Neon 16/12/2026
khuyến nghị chuyển từ `specialUse` sang `remoteMessaging` để tránh rủi ro bị
hệ thống/OEM đối xử như service "lạ" và để khai báo đúng bản chất; app
sideload cá nhân không vướng chính sách Play. Kèm theo: wake lock ngắn khi
xử lý frame, watchdog 10 phút, và `BootReceiver` bắt
`ForegroundServiceStartNotAllowedException` để hiện thông báo dự phòng thay
vì chết âm thầm.

## Token

Không có token/URL bí mật nào hardcode trong mã nguồn. `APP_TOKEN` nhập trong
UI, mã hoá AES-256-GCM bằng khoá trong **AndroidKeyStore** (`TokenStore`);
SharedPreferences chỉ chứa ciphertext + IV. Hạn chế: máy đã root/mở khoá thì
tiến trình cùng UID vẫn nhờ Keystore giải mã được — lớp này chống trích xuất
file prefs, không chống máy bị chiếm. Không dùng được
EncryptedSharedPreferences vì toolchain không có androidx.

## Cài đặt trên HyperOS (POCO F5)

1. Cài APK, mở app, nhập **Hub URL** (`https://…`) và **App token**, bấm
   *Lưu cấu hình*, bật công tắc *Kết nối nền* ở Tổng quan, cho phép thông báo.
2. Bấm *Miễn tối ưu pin* trong Cài đặt và đồng ý.
3. Thủ công trên HyperOS (app không tự làm được):
   - Cài đặt → Ứng dụng → ACTION Hub → **Tự khởi động (Autostart): BẬT**.
   - **Tiết kiệm pin của ứng dụng → Không hạn chế (No restrictions)**.
   - Màn hình đa nhiệm → giữ thẻ ACTION Hub → **khoá** (ổ khoá) khỏi bị dọn.
   - Nếu có mục "Tạm dừng ứng dụng khi không dùng" → tắt.
4. Bấm *Gửi thông báo thử trên máy* để kiểm tra mức đã chọn.
5. Trạng thái trong app phải hiện **Đã kết nối**; thông báo thường trực
   "ACTION Hub — Đã kết nối …" luôn hiện khi dịch vụ chạy (đây là yêu cầu của
   foreground service; có thể giảm độ ưu tiên kênh `hub_status` trong cài đặt
   hệ thống nhưng đừng tắt hẳn).

## Đo pin (kế hoạch kiểm chứng trên máy thật)

Chưa đo trên máy thật. Cách đo đề xuất:

1. Sạc đầy, bật hub, để máy qua đêm 8 giờ không dùng (Wi-Fi nhà), ghi % pin
   tụt; lặp lại một đêm tắt hub để so sánh. Kỳ vọng: ping 120s Wi-Fi / 50s 4G là lưu
   lượng rất nhỏ, phần hao chính là radio wake-up mỗi ping.
2. `adb shell dumpsys batterystats --charged app.actionhub` sau 24 giờ dùng
   bình thường; xem `dumpsys activity services app.actionhub` và số lần
   reconnect trong lịch sử/trạng thái.
3. Nếu hao pin rõ rệt: kiểm tra vòng reconnect trước; chu kỳ ping hiện tại
   (120s Wi-Fi / 50s 4G) đã cân bằng NAT timeout mạng di động với radio
   wake-up, tăng nữa sẽ chậm phát hiện kết nối chết.

## Build & test

Toolchain thủ công giống `blackscreen-app`: aapt2 + javac + d8 + zipalign +
apksigner, không Gradle. `android-env.sh` tự dò JDK/SDK (honour `JAVA_HOME`,
`ANDROID_HOME` nếu đã đặt).

```bash
./build.sh   # tạo ActionHub.apk; lần đầu tự sinh keystore.jks + .env (gitignored)
./check.sh   # unit test JVM + audit manifest/quyền + verify chữ ký + sha256
```

`check.sh` chạy: test codec frame (masking, fragmentation, độ dài 16/64-bit,
lỗi giao thức), reassembler, `Sec-WebSocket-Accept` theo ví dụ RFC 6455,
JSON, dedupe (cap/TTL/persist), backoff (trần/jitter/reset), parse URL, và
**integration test loopback TLS** với hub giả (handshake thật, frame masked,
alert bị chia mảnh kèm ping xen giữa, ACK, đóng kết nối). Sau đó audit quyền
và tính toàn vẹn APK.

## Hạn chế đã biết

- Chưa chạy trên máy thật: hành vi HyperOS giết nền, heads-up, reboot
  autostart, hao pin đều cần kiểm chứng trên POCO F5.
- Một kết nối duy nhất, một hub duy nhất; đổi cấu hình sẽ nối lại ngay.
- Cảnh báo nhận khi app bị buộc dừng (force stop) sẽ mất phía websocket —
  đó là lý do kênh dự phòng Web Push + dedupe theo `id` tồn tại.
- JSON parser chỉ phục vụ giao thức hub (object phẳng); không phải parser
  JSON tổng quát.
- Frame/message giới hạn 1 MiB; cảnh báo lớn hơn sẽ làm rớt kết nối và nối lại.

## Mức thông báo theo loại (chỉnh trong app)

Mỗi loại cảnh báo (approval/manual/decision/test/info) chọn một mức trong
app, áp dụng ngay cho cảnh báo tiếp theo:

| Mức | Kênh | Hành vi |
|---|---|---|
| Kêu to | `level_loud` (IMPORTANCE_HIGH) | chuông + rung, đủ điều kiện hiện popup heads-up |
| Rung + popup | `level_popup` (IMPORTANCE_HIGH) | rung, không chuông, đủ điều kiện hiện popup heads-up |
| Chỉ rung | `level_vibrate` (IMPORTANCE_DEFAULT) | rung, không chuông, không popup |
| Lặng lẽ | `level_silent` (IMPORTANCE_LOW) | không chuông/rung/popup, vẫn vào khay thông báo |
| Tắt hẳn | — | không hiện; vẫn ACK kèm `"suppressed":true` (hub bỏ qua field lạ) |

Mặc định: approval=Kêu to, manual=Rung + popup, decision=Chỉ rung, test/info=Lặng lẽ.
Kênh Android không đổi được importance/âm thanh sau khi tạo, nên app tạo
kênh theo mức và định tuyến từng loại vào kênh tương ứng; loại cảnh báo
hiện ở tiền tố tiêu đề. Kênh `kind_*` của bản cũ bị xoá khi nâng cấp.
Lưu ý: nếu người dùng tự chỉnh một kênh `level_*` trong cài đặt hệ thống
thì chỉnh tay đó thắng cấu hình trong app cho mọi loại dùng kênh đó.

## Tổng quan, lịch sử và cài đặt

- **Tổng quan** hiển thị trạng thái WebSocket sau khi hub trả lời `hello-ok`, số lần kết nối lại trong phiên, thời gian chờ thử lại, lần kết nối thành công và cảnh báo từ hub gần nhất. Độ trễ ACK là thời gian từ khi gửi ACK tới khi nhận `ack-ok` khớp ID trên cùng kết nối.
- **Lịch sử** giữ 100 cảnh báo mới nhất. Dùng giờ của hub, giảm dần rồi theo ID nếu trùng mili giây. Giờ nhận là dự phòng. Các nhóm ngày và giờ tuyệt đối dùng múi giờ máy. Chạm một thẻ để chuyển đã đọc/chưa đọc, hoặc lọc và đánh dấu tất cả. Bản thử cục bộ không làm thay đổi mốc phát lại. Lịch sử không lưu nội dung hoặc liên kết của thông báo.
- **Cài đặt** giữ token đã lưu nếu để trống. Nếu đổi địa chỉ Hub và muốn dùng lại token, cần xác nhận. Chọn từng loại để đổi mức. Ví dụ nút thử sẽ vào khay mà không rung, không chuông khi giữ mức mặc định.

### Cập nhật an toàn

Dùng đúng khoá ký đã dùng cho bản đang cài, giữ nguyên `keystore.jks` và `.env` ngoài Git. Cài đè bằng `adb install -r ActionHub.apk`. Không xoá ứng dụng hay dữ liệu. Nếu Android báo khác chữ ký, dừng và dùng lại khoá gốc. Gỡ cài đặt sẽ xoá dữ liệu riêng và khoá AndroidKeyStore. APK do CI ký tạm chỉ để kiểm thử.

### Kiểm tra trên máy ảo

Sau khi build, đặt `ANDROID_SERIAL` trỏ tới AVD mới, trống (API 30) rồi chạy `./test/device/check.sh` trong thư mục Android với lịch sử Git đầy đủ. Bài kiểm thử tạo một APK instrumentation riêng, cài bản 1.0 từ Git, ghi token giả qua AndroidKeyStore, cài đè và kiểm tra giải mã, URL, mức tuỳ chọn, chống trùng, mốc phát lại, lịch sử và trạng thái đọc qua lần mở tiếp theo. Ảnh trong `build/device/screenshots/` dùng màn hình ứng dụng thật với các sự kiện và trạng thái kết nối mô phỏng. Không chạy bài kiểm thử này trên điện thoại cá nhân.

### Kiểm tra khay và popup trên HyperOS

Bản cũ có thể lưu mức “Chỉ rung” ngay khi mở danh sách. Nếu manual đang
ở mức này, mở **Tổng quan** sau khi nâng cấp và chọn **Rung và popup**
hoặc **Giữ chỉ rung**. Trước khi xác nhận, app tiếp tục chỉ rung. Sau khi
chọn, app không hỏi lại. Bạn vẫn có thể đổi trong **Cài đặt → Mức thông báo**.
Cài mới hoặc chưa lưu mức manual thì mặc định dùng Rung và popup.

Trong cài đặt HyperOS, kiểm tra quyền
thông báo nổi của ACTION Hub và từng kênh HIGH nếu máy có mục này.
Không cần quyền vẽ trên ứng dụng khác.

1. Dùng bản cùng chữ ký để nâng cấp tại chỗ. Kiểm tra kết nối và các mức
   đã lưu. Mở khóa, để màn hình sáng, đóng khay và tắt Không làm phiền.
2. Xóa nhóm cũ. Gửi các ID mới theo thứ tự approval → manual → info → test.
   Cách nhau 30 giây để có mốc so sánh. Kiểm tra chuông và popup approval,
   rung và popup manual, không chuông/rung/popup với info và test.
3. Mở nhóm ACTION Hub. Mong đợi test → info → manual → approval. Kiểm tra
   cả khi có tin cũ đến trễ. Chạm từng tin để kiểm tra đích mở.
4. Đổi thứ tự để manual đến đầu tiên, rồi lặp lại khi nhóm đã tồn tại.
   Thử thêm một lượt gửi sát nhau (1–2 giây). Ghi số popup trên tổng số
   lần gửi theo loại, khoảng cách, trạng thái màn hình và vị trí trong nhóm.
   Dùng ID mới vì app bỏ qua bản gửi trùng.

Thông báo tổng hợp im lặng chứa tối đa sáu tiêu đề tại lần gửi gần nhất.
Android có thể thay nội dung tổng hợp bằng các thông báo con và tự xếp
hạng nhóm so với ứng dụng khác. HIGH cho phép hệ thống hiện popup.
HyperOS vẫn quyết định hiển thị và có thể hạn chế khi gửi dồn.

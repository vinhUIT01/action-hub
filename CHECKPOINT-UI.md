# Tiến độ UI · 29/12/2026

Các nhánh Android nối tiếp nhau. Khi merge, giữ lịch sử commit hoặc đổi base và kiểm tra lại diff của PR kế tiếp. Không dùng khoá ký tạm trên CI để cập nhật máy thật.

## 1. Lịch sử · `ui/android-history` → `main`

- Trước đây app chèn bản phát lại ở đầu và lấy giờ nhận. Nay dùng `ts` (ms) của hub giảm dần, cùng thời điểm thì theo ID tăng dần. Nếu giờ không hợp lệ, dùng giờ nhận nhưng không tăng `hello.since`. Thông báo hệ thống cũng dùng giờ sự kiện. ACK vẫn dùng giờ hiển thị.
- Lưu tối đa 100 bản ghi duy nhất, chỉ gồm ID, loại, thời điểm, kênh và trạng thái đọc. Đọc được dữ liệu bốn trường cũ, bỏ dòng log trùng, mặc định chưa đọc. Không sửa cấu hình, KeyStore, mức thông báo hoặc Worker.
- Đã chạy `cd android && ./build.sh && ./check.sh` (150 kiểm thử, gồm TLS loopback, kiểm tra quyền, chữ ký và APK), `node worker/test.mjs` từ gốc. Xem GitHub Actions trên PR để biết kết quả CI của từng SHA.

## 2. WebSocket · `ui/android-websocket` → `ui/android-history`

- [PR 1](https://github.com/vinhUIT01/action-hub/pull/1) đã xanh tại `77e7a7c`.
- Trạng thái sống trong phiên dịch vụ. Chỉ hiện đã kết nối khi nhận `hello-ok` trên socket hiện hành. Lưu mốc kết nối và cảnh báo từ hub riêng với thao tác thử trên máy. Hiển thị số lần thử lại thực tế trong phiên, thời gian đếm ngược theo lịch backoff và độ trễ khứ hồi ACK khi khớp ID. Không hiển thị host hoặc lỗi thô.
- Vẫn giữ `hello/deviceId/since`, ping/pong, ACK và POST dự phòng, chống trùng, kênh và cấu hình. Thiết bị mất mạng chờ mạng trở lại. Sau khi tiến trình chết không khôi phục trạng thái đang kết nối từ tệp.
- Build và kiểm tra chữ ký thành công. 150 kiểm thử JVM cùng 18 kiểm thử trạng thái đã qua. CI của nhánh chạy thêm bộ Worker.

## 3. Giao diện và cập nhật · `ui/android-dashboard` → `ui/android-websocket`

- [PR 2](https://github.com/vinhUIT01/action-hub/pull/2) đã xanh tại `f2b6087`. Ba màn hình dùng Android Views gốc. Cài đè bản 1.1 (code 2) dùng lại package, KeyStore alias và các khoá cấu hình. Để trống ô token sẽ giữ nguyên. Xoá token và đổi địa chỉ khi dùng lại token cần xác nhận.
- Build, 169 kiểm thử Android và audit APK đã qua. Chạy thử nâng cấp và chụp ảnh bằng `android/test/device/check.sh` trên AVD trống. Kiểm tra artifact `android-inbox-screenshots` trên PR. Xem chi tiết trong `android/README.md`.
- Không gỡ cài đặt trên máy người dùng, không cài APK ký tạm từ CI. Kiểm tra trên POCO/HyperOS và iPhone thật vẫn cần thiết cho hành vi nền.


## Tiếp tục · 30/12/2026 (giờ Việt Nam)

- AVD dùng chung một thư mục chỉ định cho tệp chỉ mục và cấu hình. [Lần chạy sau khi sửa AVD](https://github.com/vinhUIT01/action-hub/actions/runs/52590687122) đã qua `seed`, `verify`, `reopen`, sau đó lỗi khi đọc PNG từ thư mục riêng. Chỉ ảnh mẫu của bài kiểm thử được xuất qua MediaStore. CI lưu sáu ảnh trong artifact `android-inbox-screenshots`.
- Khi lưu trống, kiểm tra URL được chuẩn hoá, giải mã được chuỗi thử trước và sau khi lưu, bản mã và IV giữ nguyên cả sau lần mở kế tiếp. Chỉ dùng máy ảo với dữ liệu giả. Không cần token thật.
- Xem CI của [PR 3](https://github.com/vinhUIT01/action-hub/pull/3) và [iOS PR 1](https://github.com/vinhUIT01/action-hub-ios/pull/1) trên đúng commit đầu nhánh. Bàn giao Muse/Morton duyệt trước khi merge theo thứ tự 1 → 2 → 3. [PR 4](https://github.com/vinhUIT01/action-hub/pull/4) sửa mốc phát lại trùng mili giây, có thể merge sau 1. Triển khai Worker cần duyệt riêng.

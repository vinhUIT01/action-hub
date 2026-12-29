# Tiến độ UI · 29/12/2026

Các nhánh Android nối tiếp nhau. Khi merge, giữ lịch sử commit hoặc đổi base và kiểm tra lại diff của PR kế tiếp. Không dùng khoá ký tạm trên CI để cập nhật máy thật.

## 1. Lịch sử · `ui/android-history` → `main`

- Trước đây app chèn bản phát lại ở đầu và lấy giờ nhận. Nay dùng `ts` (ms) của hub giảm dần, cùng thời điểm thì theo ID tăng dần. Nếu giờ không hợp lệ, dùng giờ nhận nhưng không tăng `hello.since`. Thông báo hệ thống cũng dùng giờ sự kiện. ACK vẫn dùng giờ hiển thị.
- Lưu tối đa 100 bản ghi duy nhất, chỉ gồm ID, loại, thời điểm, kênh và trạng thái đọc. Đọc được dữ liệu bốn trường cũ, bỏ dòng log trùng, mặc định chưa đọc. Không sửa cấu hình, KeyStore, mức thông báo hoặc Worker.
- Đã chạy `cd android && ./build.sh && ./check.sh` (150 kiểm thử, gồm TLS loopback, kiểm tra quyền, chữ ký và APK), `node worker/test.mjs` từ gốc. Xem GitHub Actions trên PR để biết kết quả CI của từng SHA.

## Tiếp tục

1. Bổ sung trạng thái WebSocket, lịch thử lại và độ trễ từ ACK khớp ID.
2. Dựng giao diện tiếng Việt, kiểm tra cài đè cùng chữ ký với dữ liệu giả, chụp màn hình.
3. Đồng bộ giao diện ở repo `vinhUIT01/action-hub-ios`. Không triển khai hub hay thay token.

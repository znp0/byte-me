# P1.11 — Chọn HikariCP và Tomcat trên Kaggle CPU

**Kết quả lịch sử, chưa chốt mục 11 cho Phase 2 hiện tại.** JAR `9f84e25`
chưa có BCrypt bulkhead và các tối ưu Cart/Food/JDBC. Cần đo lại bằng build mới
theo [quy trình có kiểm tra commit](../../script/README.md#p111--chọn-hikari-và-tomcat).

**Giữ đối chứng Hikari 50, Tomcat 200 cho benchmark.** Cả 7 phương án
thay thế đều làm giảm successful RPS của Cart và Foods quá 5% và tăng độ trễ
quá 10%. Không thay đổi cấu hình triển khai. Ứng dụng không đặt tường minh
hai giới hạn này trong `application.yml`. Phép đo chưa xác định được cấu hình
đáp ứng đủ tải và không kiểm thử riêng giá trị mặc định của ứng dụng.

## Phạm vi và kết quả

Đo ngày 15/12/2026 trên commit `9f84e25`, trước P1.10. Cùng một JAR, BCrypt,
fixture và môi trường Kaggle CPU 4 lõi, RAM 30 GiB, Java 21, heap 2–6 GiB,
MySQL 8.0.46 và k6 2.4.0. Bài `mixed-login-60` đặt mục tiêu 200 Cart GET,
300 Foods và 60 Login mỗi giây, 100 VU cấp trước cho mỗi API.
Mỗi cấu hình có 3 lượt đo 60 giây sau 10 giây warm-up, nghỉ 10 giây giữa các lượt.
Bước Tomcat dùng lại đối chứng 50/200 của bước Hikari.

Bảng ghi trung vị successful RPS từng API. Pending là trung vị của số luồng
đang chờ kết nối cao nhất quan sát được mỗi lượt. CPU là chi phí JVM và MySQL tính
bằng tổng CPU (%) chia cho tổng successful RPS trong từng lượt rồi lấy trung vị.
Điểm được tính theo [quy tắc đã chốt](../../script/README.md#p111--chọn-hikari-và-tomcat).
Cần đạt ít nhất 1,05 và qua mọi ngưỡng bảo vệ từng API.

| Hikari | Tomcat | Cart | Foods | Login | Pending | CPU | Điểm |
|---:|---:|---:|---:|---:|---:|---:|---:|
| **50** | **200** | **67,32** | **66,06** | **17,84** | 7 | 2,45 | **1,000** |
| 4 | 200 | 28,62 | 33,29 | 20,09 | 170 | 4,61 | 0,188 |
| 8 | 200 | 36,21 | 42,70 | 19,81 | 150 | 3,82 | 0,247 |
| 12 | 200 | 42,97 | 51,11 | 18,94 | 133 | 3,25 | 0,336 |
| 16 | 200 | 47,94 | 55,50 | 18,54 | 127 | 3,03 | 0,446 |
| 50 | 32 | 27,54 | 28,38 | 19,78 | 0 | 4,94 | 0,391 |
| 50 | 64 | 39,21 | 40,31 | 19,32 | 0 | 3,79 | 0,586 |
| 50 | 100 | 53,34 | 52,55 | 18,13 | 0 | 3,00 | 0,668 |

- Với Hikari 16, pending tăng từ 7 lên 127. p95 Cart tăng từ 1,79 lên
  4,55 giây và Foods tăng từ 1,78 lên 4,12 giây. Login tăng 3,95% RPS
  nhưng p99 cũng tăng 24,26%.
- Với Tomcat 32, Login tăng 10,90% RPS và p99 giảm 20,45%. Cart và Foods
  mất lần lượt 59,09% và 57,04% RPS. Ngay cả Tomcat 100 cũng làm cả hai
  API mất hơn 20% RPS dù pending giảm về 0.
- Cả 72 phép đo API đều hụt tải. Trong các lượt chính, k6 ghi nhận 164.391
  request thành công, 0 lỗi, 0 từ chối và 642.595 lượt bị bỏ qua trước khi
  gửi. Riêng 50/200 có 28.113 request thành công và 72.358 lượt bị bỏ qua.
  Do đó không thể kết luận hệ thống phục vụ được 560 request/giây.

## Kiểm chứng và dữ liệu

Đã đối chiếu 24 manifest, trạng thái hoàn tất, cấu hình, dữ liệu warm-up,
kết quả k6 và CSV từng lượt. Cả 290 mẫu định kỳ đều có CPU của JVM, MySQL,
k6 và Hikari pending. Không ghi nhận lỗi lấy mẫu hoặc chu kỳ bị bỏ lỡ.
Tính lại từ CSV cho ra cùng kết quả và quyết định như trong ZIP.

- [comparison.csv](comparison.csv) có 24 dòng cho 8 cấu hình × 3 API.
  RPS, p95 và p99 là trung vị. Các cột delta tính theo % so với 50/200.
  Các số đếm cộng cả 3 lượt. `load_met` đếm số lượt đạt tải.
  Chỉ số tài nguyên chung lặp lại trên từng dòng API của cùng cấu hình.
- [plan.json](plan.json), [results.json](results.json), [hikari.json](hikari.json),
  [selection.json](selection.json) và [selected-config.json](selected-config.json)
  lưu kế hoạch, số liệu, lý do loại và cấu hình dùng lại.
- [p11.zip](p11.zip) giữ nguyên toàn bộ log, manifest, CSV và script đã chạy.
  Từ thư mục này, dùng `sha256sum -c SHA256SUMS` và `unzip -n p11.zip`
  để kiểm tra và mở dữ liệu gốc. Git bỏ qua bản giải nén của `raw/` và script.

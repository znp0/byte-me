# Đo hiệu năng từng API ByteMe

## Chuẩn bị dataset

Từ thư mục gốc repo, dùng JDK 21 và chạy một trong hai lệnh sau. Mỗi lần chạy sẽ thay thế bộ file trong `kaggle/dataset/benchmark/`.

```bash
# Mốc Pha 1 theo kế hoạch Pha 2, mặc định là 510f641
bash kaggle/script/prepare-dataset.sh

# Bản cần so sánh, dùng commit đã lưu
bash kaggle/script/prepare-dataset.sh HEAD
```

Script build JAR và lấy `seed.sql` từ Git archive của commit đã chọn.

- Với baseline `510f641`, dataset có thêm `schema.sql`. Notebook nạp schema và dữ liệu mẫu trước khi chạy ứng dụng.
- Với bản dùng Flyway, JAR chứa các migration. Ứng dụng khởi tạo bảng và Hibernate kiểm tra schema trước khi notebook nạp `seed.sql` sau khi healthcheck báo `UP`.

Hai script đo tải lấy từ thư mục hiện tại để dùng cùng kịch bản cho hai phiên bản. Upload **nội dung** thư mục `kaggle/dataset/benchmark/` thành một phiên bản Kaggle Dataset riêng cho mỗi lần build.

## Chạy trên Kaggle

1. Import `byteme_kaggle_benchmark.ipynb` vào phiên CPU mới, bật Internet và gắn một dataset đã chuẩn bị.
2. Chọn **Run All**. Notebook kiểm tra SHA-256 trước khi nạp SQL, sinh khóa JWT và bật Actuator health/metrics trên loopback. Dùng phiên mới cho mỗi lần đo để bắt đầu từ cùng dữ liệu.
3. Tải thư mục Output mang tên commit. Đối chiếu `revision.txt` và `SHA256SUMS` khi so sánh hai lần chạy. Giữ cùng cấu hình máy, mức tải và phiên bản script.

## Kịch bản và kết quả

k6 chạy tuần tự từng API. Mỗi API có ba lượt độc lập ở 50, 200 và 500 VU, mỗi lượt giữ tải 60 giây. Mỗi VU nghỉ 100 ms sau từng yêu cầu. Token của khách An được cấp trước khi đo. Chỉ bài đăng nhập gọi API cấp token trong vòng lặp.

| Kịch bản | Yêu cầu |
| --- | --- |
| foods | GET /api/foods |
| search | GET /api/foods/search?q=phở |
| cart | GET /api/cart |
| login | POST /api/auth/token |
| cart_write | PUT /api/cart/items/1 |

Bài ghi luân phiên gửi số lượng 1 và 2 cho cùng một món trong giỏ của An. Kết quả phản ánh tranh chấp trên một giỏ. Bài này chạy cuối để dữ liệu đọc ổn định.

- `summary.csv` ghi số yêu cầu, RPS, tỷ lệ lỗi, tỷ lệ HTTP 200, P50/P90/P95/P99 và độ trễ lớn nhất theo API và mức tải. `passed` yêu cầu P95 dưới 500 ms, P99 dưới 1.200 ms, lỗi dưới 1% và trên 99% phản hồi HTTP 200.
- `server.csv` lấy mẫu khoảng 5 giây một lần. Actuator cung cấp CPU của JVM, số luồng chờ kết nối Hikari, RPS và thời gian xử lý trung bình của route. MySQL Performance Schema cung cấp số câu SELECT/INSERT/UPDATE/DELETE và thời gian trung bình mỗi câu trong khoảng đo trên toàn schema `starter`. Cột thời gian để trống khi không có sự kiện.
- `load_test_report.png` so sánh P95 và RPS theo mức tải.

Báo cáo cũ trong `kaggle/results/phase1-baseline/` dùng commit `ed8be73` và gộp nhiều API. Dùng kết quả từ `510f641` với cùng kịch bản tách API làm mốc so sánh cho Pha 2.

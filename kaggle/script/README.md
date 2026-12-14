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

Các file `benchmark.py`, `load.js` và `manifest.py` lấy từ thư mục hiện tại để dùng cùng bộ đo cho hai phiên bản. Build lại cả hai dataset khi đổi script. Dataset cũ thiếu `manifest.py` sẽ không chạy được với notebook mới. Upload **nội dung** thư mục `kaggle/dataset/benchmark/` thành một phiên bản Kaggle Dataset riêng cho mỗi lần build.

## Chạy trên Kaggle

1. Import `byteme_kaggle_benchmark.ipynb` vào phiên CPU mới, bật Internet và gắn một dataset đã chuẩn bị.
2. Chọn **Run All**. Notebook kiểm tra SHA-256 trước khi nạp SQL, sinh khóa JWT và bật Actuator health/metrics trên loopback. Dùng phiên mới cho mỗi lần đo để bắt đầu từ cùng dữ liệu.
3. Tải thư mục Output mang tên commit. Đối chiếu `revision.txt` và `SHA256SUMS` khi so sánh hai lần chạy. Giữ cùng cấu hình máy, mức tải và phiên bản script.

## Kiểm tra môi trường trước khi tổng hợp (P0.1)

Notebook tạo `manifest.json` trong thư mục output của commit trước khi khởi động backend. Manifest ghi commit ứng dụng, SHA-256 của JAR, seed, schema nếu có và các script trong dataset. Đây là bản ghi đầu vào. Kiểm tra cả `summary.csv` và `server.csv` để xác nhận lượt đo đã hoàn tất.

- Phiên bản Java, MySQL server, k6 và Python được lấy trong phiên chạy. Kaggle có thể cập nhật các gói giữa hai phiên.
- CPU gồm model, kiến trúc, số CPU logic, số CPU được phép dùng và quota theo số lõi. RAM và giới hạn bộ nhớ tính bằng byte. Với cgroup, `max` nghĩa là không thấy giới hạn hữu hạn, `null` nghĩa là không đọc được thông tin.
- Cấu hình ghi lại các tham số JVM truyền khi chạy, số kết nối Hikari tối đa, số luồng Tomcat tối đa, các mức VU và thời lượng.

Sau khi tải output của từng lượt về các thư mục riêng, chạy từ gốc repo trước khi tổng hợp.

```bash
python3 kaggle/script/manifest.py before/manifest.json after/manifest.json
```

Có thể truyền thêm nhiều file. Lệnh trả mã 1 và liệt kê trường khác nhau hoặc không xác định. Hãy kiểm tra nguyên nhân trước khi gộp số liệu. Khi so sánh hai commit khác nhau, cho phép khác JAR, `revision.txt` và `schema.sql` do chuyển sang Flyway. Seed, script, môi trường và cấu hình đo vẫn phải khớp. Khi cùng commit, dùng lại đúng dataset để tránh khác SHA-256 của JAR giữa các lần build.

Kiểm thử phần manifest bằng `python3 -m unittest discover -s kaggle/script -p 'test_manifest.py'`.

## Kịch bản và kết quả

k6 chạy tuần tự từng API. Mỗi API có ba lượt độc lập ở 50, 200 và 500 VU, mỗi lượt giữ tải 60 giây. Mỗi VU nghỉ 100 ms sau từng yêu cầu. Hai API danh sách và tìm kiếm vẫn cho phép truy cập ẩn danh.

Trước khi đo, `benchmark.py` tạo số tài khoản bằng mức VU cao nhất (mặc định 500), mỗi tài khoản có một giỏ riêng chứa ba món giống giỏ mẫu của An. Script đăng nhập từng khách và kiểm tra chủ giỏ, ID giỏ và ID dòng món ăn qua API. Bước chuẩn bị nằm ngoài thời gian đo. JWT được lưu trong thư mục tạm, tự xóa khi kết thúc.

Chỉ chạy trên database `starter` mới nạp seed của phiên benchmark. Script cần quyền ghi qua MySQL CLI và dùng dải ID từ 10001. Nếu chạy lại, hãy tạo phiên mới. Khi đổi phiên bản ứng dụng, hãy build lại cả hai dataset với cùng `benchmark.py` và `load.js`.

| Kịch bản | Yêu cầu |
| --- | --- |
| foods | GET /api/foods |
| search | GET /api/foods/search?q=phở |
| cart | GET /api/cart |
| login | POST /api/auth/token |
| cart_write | PUT /api/cart/items/{cartItemId} |

Trong mỗi tiến trình k6, VU thứ N dùng tài khoản thứ N suốt lượt đo. Bài đăng nhập dùng email riêng của VU. Hai bài giỏ hàng dùng JWT đã cấp. Bài ghi chạy cuối và luân phiên số lượng 1 và 2 cho món có `foodId=1` theo `cartItemId` riêng của từng giỏ.

Kết quả cũ trong `phase2-baseline-510f641` và `local-510f641-vs-e9a4a81` dùng chung một giỏ. Để đánh giá thay đổi code, chỉ so sánh hai lượt cùng dùng giỏ độc lập.

- `summary.csv` ghi số yêu cầu, RPS, tỷ lệ lỗi, tỷ lệ HTTP 200, P50/P90/P95/P99 và độ trễ lớn nhất theo API và mức tải. `passed` yêu cầu P95 dưới 500 ms, P99 dưới 1.200 ms, lỗi dưới 1% và trên 99% phản hồi HTTP 200.
- `server.csv` lấy mẫu khoảng 5 giây một lần. Actuator cung cấp CPU của JVM, số luồng chờ kết nối Hikari, RPS và thời gian xử lý trung bình của route. MySQL Performance Schema cung cấp số câu SELECT/INSERT/UPDATE/DELETE và thời gian trung bình mỗi câu trong khoảng đo trên toàn schema `starter`. Cột thời gian để trống khi không có sự kiện.
- `load_test_report.png` so sánh P95 và RPS theo mức tải.

Báo cáo cũ trong `kaggle/results/phase1-baseline/` dùng commit `ed8be73` và gộp nhiều API. Dùng kết quả từ `510f641` với cùng kịch bản tách API làm mốc so sánh cho Pha 2.

Xem [kết quả local với 500 giỏ độc lập](../results/local-multi-510f641-vs-e9a4a81/README.md) cho hai bản `510f641` và `e9a4a81`.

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

Các file `runner.py`, `benchmark.py`, `load.js` và `manifest.py` lấy từ thư mục hiện tại để dùng cùng bộ đo cho hai phiên bản. Build lại cả hai dataset khi đổi script. Dataset cũ thiếu `runner.py` sẽ không chạy được với notebook mới. Upload **nội dung** thư mục `kaggle/dataset/benchmark/` thành một phiên bản Kaggle Dataset riêng cho mỗi lần build.

## Chạy trên Kaggle

1. Import `byteme_kaggle_benchmark.ipynb` vào phiên CPU mới, bật Internet và gắn một dataset đã chuẩn bị.
2. Sửa ô `Config` rồi chọn **Run All**. Sau khi cài đặt, có thể chạy lại từ ô cấu hình. Khi đổi dataset hãy khởi động phiên mới để Python nạp đúng script.
3. Tải thư mục Output. Mỗi lượt lưu dưới `<commit>/<hash cấu hình>/<run ID>/`. Hash lấy từ 16 ký tự đầu SHA-256 của cấu hình JSON đã sắp xếp khóa. Run ID được tạo ngẫu nhiên. Chạy lại cùng cấu hình tạo thư mục mới.

## Tham số bộ chạy (P0.2)

Notebook và CLI dùng chung `runner.Config`. Ví dụ đo nhanh với hai API và tách cổng Actuator, lưu thành `smoke.json` nếu dùng CLI.

```json
{
  "apis": ["foods", "cart_write"],
  "levels": [2, 5],
  "duration": "5s",
  "warmup": "2s",
  "runs": 2,
  "app_url": "http://127.0.0.1:8080",
  "metrics_url": "http://127.0.0.1:9090",
  "jvm": ["-Xms2g", "-Xmx6g"],
  "hikari_maximum_pool_size": 50,
  "tomcat_max_threads": 200
}
```

- `apis` chọn và sắp thứ tự các API trong bảng bên dưới. Mỗi lượt chạy lần lượt từng API với từng mức `levels`. Ví dụ trên tạo 2 thư mục, mỗi thư mục có 4 dòng kết quả.
- `duration` và `warmup` nhận số nguyên dương kèm `s`, `m` hoặc `h`. Đặt `warmup="0s"` để bỏ bước tạo tải làm nóng. Trước mỗi phép đo, runner vẫn gọi thử route để khởi tạo metric. Warm-up dùng tiến trình k6 riêng, kết thúc trước mốc lấy mẫu đầu tiên. Warm-up ghi giỏ có thể thay đổi số lượng món trong lượt hiện tại.
- Mặc định chạy cả 5 API, 50/200/500 VU, warm-up 10 giây và đo 60 giây mỗi tổ hợp, lặp toàn bộ 3 lần. Riêng thời gian tạo tải khoảng 52 phút 30 giây. Có thể dùng một lượt để smoke test.
- Hai URL dùng HTTP loopback, mặc định cùng cổng 8080. Đặt `metrics_url` sang cổng khác để tách health và metrics. `jvm` hỗ trợ `-Xms`, `-Xmx`, `-XX:ActiveProcessorCount`. Thông số mặc định của JVM, Hikari và Tomcat như ví dụ.

### Chạy từ dòng lệnh

Chạy **runner trong dataset đã build**. Cần Linux, Java 21, Python 3 với requests, OpenSSL, sha256sum, k6 và MySQL 8 dành riêng cho benchmark. Lệnh `mysql` phải kết nối được không cần tương tác, có quyền tạo/xóa database và user tạm, cấp quyền trong schema vừa tạo và đọc Performance Schema. JVM kết nối đến cùng MySQL qua localhost, `mysql_port` mặc định 3306. Không chạy trên database dùng chung hoặc production.

```bash
python3 kaggle/dataset/benchmark/runner.py --config smoke.json --output /tmp/byteme-results
```

Mỗi lượt khởi tạo database, tài khoản MySQL, cặp khóa RSA và JVM mới. Khi hoàn tất hoặc có lỗi Python, runner dừng k6 và JVM, dọn các tài nguyên tạm của lượt đó. Lỗi thực thi dừng các lượt còn lại. Nếu tiến trình bị kill cưỡng bức, kiểm tra tài nguyên còn sót lại trong môi trường thử nghiệm.

- Dùng lại `config.json` của lượt cũ với `--config` để chạy cùng thông số. Không lưu token hoặc khóa riêng vào output.
- `runner.log`, `server.log`, `<api>-<VU>-warmup.log`, `<api>-<VU>-k6.log` và `<api>-<VU>.json` lưu log và số liệu k6 từng phép đo.
- Chỉ tổng hợp thư mục có `status.txt` là `completed`. Lượt gặp lỗi ghi `failed`. Khi k6 trả mã 99, lượt đo vẫn hợp lệ và cột `passed` ghi `False` cho phép đo không đạt ngưỡng.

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

Kiểm thử phần manifest bằng `python3 -m unittest discover -s kaggle/script`.

## Kịch bản và kết quả

k6 chạy tuần tự từng API. Mỗi API có ba lượt độc lập ở 50, 200 và 500 VU, mỗi lượt giữ tải 60 giây. Mỗi VU nghỉ 100 ms sau từng yêu cầu. Hai API danh sách và tìm kiếm vẫn cho phép truy cập ẩn danh.

Trước khi đo, `benchmark.py` tạo số tài khoản bằng mức VU cao nhất (mặc định 500), mỗi tài khoản có một giỏ riêng chứa ba món giống giỏ mẫu của An. Script đăng nhập từng khách và kiểm tra chủ giỏ, ID giỏ và ID dòng món ăn qua API. Bước chuẩn bị nằm ngoài thời gian đo. JWT được lưu trong thư mục tạm, tự xóa khi kết thúc.

Các tài khoản thử nghiệm dùng dải ID từ 10001 trên database tạm của mỗi lượt. Khi đổi phiên bản ứng dụng, hãy build lại cả hai dataset với cùng `benchmark.py` và `load.js`.

| Kịch bản | Yêu cầu |
| --- | --- |
| foods | GET /api/foods |
| search | GET /api/foods/search?q=phở |
| cart | GET /api/cart |
| login | POST /api/auth/token |
| cart_write | PUT /api/cart/items/{cartItemId} |

Trong mỗi tiến trình k6, VU thứ N dùng tài khoản thứ N suốt lượt đo. Bài đăng nhập dùng email riêng của VU. Hai bài giỏ hàng dùng JWT đã cấp. Theo cấu hình mặc định, bài ghi chạy cuối và luân phiên số lượng 1 và 2 cho món có `foodId=1` theo `cartItemId` riêng của từng giỏ.

Kết quả cũ trong `phase2-baseline-510f641` và `local-510f641-vs-e9a4a81` dùng chung một giỏ. Để đánh giá thay đổi code, chỉ so sánh hai lượt cùng dùng giỏ độc lập.

- `summary.csv` ghi số yêu cầu, RPS, tỷ lệ lỗi, tỷ lệ HTTP 200, P50/P90/P95/P99 và độ trễ lớn nhất theo API và mức tải. `passed` yêu cầu P95 dưới 500 ms, P99 dưới 1.200 ms, lỗi dưới 1% và trên 99% phản hồi HTTP 200.
- `server.csv` lấy mẫu khoảng 5 giây một lần. Actuator cung cấp CPU của JVM, số luồng chờ kết nối Hikari, RPS và thời gian xử lý trung bình của route. MySQL Performance Schema cung cấp số câu SELECT/INSERT/UPDATE/DELETE và thời gian trung bình mỗi câu trong khoảng đo trên schema của lượt đo. Cột thời gian để trống khi không có sự kiện.
- `load_test_report.png` so sánh P95 và RPS theo mức tải.

Báo cáo cũ trong `kaggle/results/phase1-baseline/` dùng commit `ed8be73` và gộp nhiều API. Dùng kết quả từ `510f641` với cùng kịch bản tách API làm mốc so sánh cho Pha 2.

Xem [kết quả local với 500 giỏ độc lập](../results/local-multi-510f641-vs-e9a4a81/README.md) cho hai bản `510f641` và `e9a4a81`.

# Đo hiệu năng từng API ByteMe

Đối chứng trước khi tối ưu: [cấu hình và tiêu chí cố định](BASELINE.md).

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

Các file `runner.py`, `benchmark.py`, `telemetry.py`, `mysql_client.py`, `load.js`, `mixed.js`, `manifest.py` và `fixtures.py` lấy từ thư mục hiện tại để dùng cùng bộ đo cho hai phiên bản. Build lại cả hai dataset khi đổi script. Dataset cũ thiếu `mixed.js` hoặc `mysql_client.py` sẽ không chạy được với notebook mới. Upload **nội dung** thư mục `kaggle/dataset/benchmark/` thành một phiên bản Kaggle Dataset riêng cho mỗi lần build.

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
  "cart_size": 3,
  "duration": "5s",
  "warmup": "2s",
  "runs": 3,
  "cooldown_s": 2,
  "app_url": "http://127.0.0.1:8080",
  "metrics_url": "http://127.0.0.1:9090",
  "sample_interval_s": 5,
  "sample_timeout_s": 1.0,
  "jvm": ["-Xms2g", "-Xmx6g"],
  "hikari_maximum_pool_size": 50,
  "tomcat_max_threads": 200
}
```

- `apis` chọn và sắp thứ tự các API trong bảng bên dưới. Mỗi lượt chạy lần lượt từng API với từng mức `levels`. Ví dụ trên tạo 3 thư mục lượt chạy, mỗi thư mục có 4 dòng kết quả.
- `duration` và `warmup` nhận số nguyên dương kèm `s`, `m` hoặc `h`. Đặt `warmup="0s"` để bỏ bước tạo tải làm nóng. Runner gọi thử các route GET và PUT để khởi tạo metric. Nếu bỏ warm-up Checkout, mẫu HTTP đầu tiên có thể thiếu mốc ban đầu. Warm-up dùng tiến trình k6 riêng, kết thúc trước mốc lấy mẫu đầu tiên. Bài ghi giỏ khôi phục dữ liệu sau warm-up, trước khi lấy mẫu.
- Mặc định chạy 5 API ban đầu, 50/200/500 VU, warm-up 10 giây và đo 60 giây mỗi tổ hợp, lặp toàn bộ 3 lần. Với 45 phép đo và 44 khoảng nghỉ mặc định, tổng thời gian khoảng 59 phút 50 giây, chưa gồm khởi động, chuẩn bị và kiểm tra dữ liệu.
- Mặc định API dùng `127.0.0.1:8080`, Actuator dùng `127.0.0.1:9090` để vẫn đọc được health và metrics khi các luồng API đang bận. Cả hai URL chỉ cho phép HTTP loopback.
- Từ P2.17, collector dùng JWT ADMIN của fixture để đọc `hikaricp.connections.pending` và `http.server.requests`. Kịch bản k6 vẫn dùng tài khoản khách hoặc nhân viên. Khi cập nhật backend, tạo lại dataset với script mới để tránh lỗi HTTP 403 khi lấy mẫu. Không dùng dataset đã đóng băng trước P2.17 để đo bản mới.
- `sample_interval_s` là chu kỳ lấy mẫu theo giây nguyên dương. `sample_timeout_s` là timeout cho từng truy vấn Actuator và MySQL, phải dương và không vượt quá chu kỳ.
- `jvm` hỗ trợ `-Xms`, `-Xmx`, `-XX:ActiveProcessorCount`. Thông số mặc định của JVM, Hikari và Tomcat như ví dụ.

### Chạy từ dòng lệnh

Chạy **runner trong dataset đã build**. Cần Linux, Java 21, Python 3 với requests, OpenSSL, sha256sum, k6 và MySQL 8 dành riêng cho benchmark. Lệnh `mysql` phải kết nối được không cần tương tác, có quyền tạo/xóa database và user tạm, cấp quyền trong schema vừa tạo và đọc Performance Schema. JVM kết nối đến cùng MySQL qua localhost, `mysql_port` mặc định 3306. Không chạy trên database dùng chung hoặc production.

Cổng 3306 giữ cách đăng nhập quản trị qua Unix socket của Kaggle/Ubuntu. Runner kiểm tra `@@port` trước khi tạo schema để tránh dùng nhầm server. Với `mysql_port` khác 3306, mọi bước quản trị, fixture, manifest và lấy mẫu dùng TCP đến `127.0.0.1` tại cổng đó; tài khoản quản trị của lệnh `mysql` phải đăng nhập được qua TCP. JDBC cũng dùng `127.0.0.1` và cùng cổng.

```bash
python3 kaggle/dataset/benchmark/runner.py --config smoke.json --output /tmp/byteme-results
```

Mỗi lượt khởi tạo database, tài khoản MySQL, cặp khóa RSA và JVM mới. Khi hoàn tất hoặc có lỗi Python, runner dừng k6 và JVM, dọn các tài nguyên tạm của lượt đó. Lỗi thực thi dừng các lượt còn lại. Nếu tiến trình bị kill cưỡng bức, kiểm tra tài nguyên còn sót lại trong môi trường thử nghiệm.

- Dùng lại `config.json` của lượt cũ với `--config` để chạy cùng thông số. Không lưu token hoặc khóa riêng vào output.
- `runner.log`, `server.log`, `<api>-<VU>-warmup.log`, `<api>-<VU>-k6.log` và `<api>-<VU>.json` lưu log và số liệu k6 từng phép đo.
- Chỉ tổng hợp thư mục có `status.txt` là `completed`. Lượt gặp lỗi ghi `failed`. Khi k6 trả mã 99, lượt đo vẫn hợp lệ và cột `passed` ghi `False` cho phép đo không đạt ngưỡng.

## Lặp và tổng hợp (P0.6)

- `cooldown_s` là số giây nghỉ nguyên dương giữa hai phép đo liên tiếp, mặc định 10. Trong một lượt, runner nghỉ sau khi kiểm tra hoặc khôi phục dữ liệu và trước warm-up tiếp theo. Giữa hai lượt, runner nghỉ sau khi dọn JVM và database. Không nghỉ sau phép đo cuối cùng.
- Dùng `runs >= 3` và warm-up khác `0s` để tổng hợp. Cấu hình ít lượt hơn hoặc bỏ warm-up chỉ dùng để chạy thử và vẫn lưu kết quả từng lượt.
- Runner chỉ gộp các lượt vừa chạy khi đủ mọi cặp API và mức tải, cùng commit, cấu hình, môi trường, checksum và fixture. Nếu một lượt lỗi hoặc manifest không tương thích, các thư mục từng lượt vẫn được giữ nguyên.
- Thư mục `<commit>/<hash cấu hình>/aggregate-<run ID đầu tiên>/` chứa `runs.csv` với số thứ tự, ID và kết quả từng phép đo. Dùng ID để tra manifest, JSON gốc, log và mẫu tài nguyên. Các số đếm theo HTTP status và mã lỗi được giữ trong `runs.csv`.
- `aggregate.csv` ghi một dòng cho từng API, mức tải và chỉ số số học. `runs` là số lượt, `passed_runs` là số lượt đạt ngưỡng. `median`, `min`, `max` tính trên `samples` giá trị có dữ liệu, gồm cả lượt không đạt ngưỡng. Khi không có giá trị, cả ba ô để trống. Ví dụ median P95 là trung vị các P95 từng lượt. Kiểm tra `samples` trước khi so sánh độ trễ request thành công.

## Chuẩn bị và kiểm tra dữ liệu (P0.3)

`fixtures.py` chạy sau khi schema và seed đã sẵn sàng. Mỗi lượt dùng database tạm mới. Phase 1 nạp `schema.sql` và seed, Phase 2 dùng Flyway rồi nạp seed sau healthcheck. Không có thay đổi nào trong seed ứng dụng.

- Số khách hàng và giỏ riêng bằng số VU tối đa cần cấp. Bài VU từng API dùng `max(levels)`, bài arrival-rate dùng `arrival_vus`. Khi chạy mixed, cộng số VU của các scenario. ID bắt đầu từ 10001. `cart_size` nhận số nguyên từ 1 đến 50, mặc định 3. Ba món đầu lấy lần lượt từ ID 1, 2 và 14 với số lượng 2, 1 và 2. Các món bổ sung dùng ID từ 10001, mỗi món có số lượng 2. ID từng dòng giỏ được tính từ ID khách và vị trí món.
- Mỗi món trong các giỏ benchmark có tồn kho tối thiểu bằng hai lần số khách. Ví dụ với 500 khách, mỗi món có ít nhất 1.000 đơn vị, đủ cho một lần mua tối đa hai đơn vị mỗi khách. Các món ngoài giỏ giữ nguyên tồn kho.
- Runner kiểm tra số dòng seed của 7 bảng, tạo dữ liệu trong một transaction rồi đối chiếu dữ liệu thực tế với dữ liệu dự kiến. SHA-256 được tính trên các cột nghiệp vụ theo thứ tự khóa chính. Danh sách cột nằm trong `fixtures.COLUMNS`. Mật khẩu, JWT, metadata Flyway và thời điểm cập nhật tự động không tham gia checksum.
- Mỗi token khách phải đọc đúng giỏ, đúng các dòng món và số lượng. Tất cả món phải đang bán và đủ tồn kho. GET /api/cart phải trả 401 với khách ẩn danh và 403 với ADMIN. Bước xác minh này nằm ngoài thời gian đo.
- Trước mỗi phép đo, runner kiểm tra lại số dòng và checksum. Với `cart_write`, sau warm-up và sau lượt ghi, runner đưa món ID 1 trong các giỏ benchmark về số lượng 2 rồi kiểm tra lại dữ liệu và quyền. Các thay đổi ngoài dự kiến ở những dòng khác làm lượt đo thất bại.
- Khi lượt đo hoàn tất, `manifest.json` có `fixture.counts` và `fixture.logical_sha256`. So sánh manifest để đối chiếu giữa hai commit. Khi setup, reset hoặc kiểm tra quyền thất bại, xem `runner.log` và loại toàn bộ lượt có `status.txt` là `failed`, kể cả khi đã có một phần CSV.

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

Cài k6 trong PATH để chạy cả kiểm thử HTTP với server tạm trên loopback. Kiểm thử bộ chạy bằng `python3 -m unittest discover -s kaggle/script`.

## Tải hỗn hợp và đối chứng giỏ hàng (P0.7)

### Chọn cách phát tải

- `executor="constant-vus"` giữ cách đo cũ. Mỗi mức trong `levels` là số VU đồng thời. Mỗi VU nghỉ 100 ms sau request.
- `executor="constant-arrival-rate"` dùng `levels` làm số iteration mục tiêu mỗi giây. Mỗi iteration gửi một request và không chèn thời gian nghỉ. `arrival_vus` (mặc định 50) cố định số VU cấp trước cho mỗi scenario. Tăng giá trị này nếu thiếu VU và kiểm tra CPU, RSS của k6 trước khi kết luận về backend.
- Với `mixed_load={}`, các API chạy tuần tự. Đặt `mixed_load` để thay thế `apis` và `levels` bằng ít nhất hai trong ba API `login`, `foods`, `cart`. Mỗi scenario trong `mixed.js` có lịch và nhóm VU riêng, chạy đồng thời cùng thời lượng. Đơn vị tải theo `executor`.

Ví dụ `mixed.json` để đo độ trễ Foods và Cart khi có tải Login.

```json
{
  "executor": "constant-arrival-rate",
  "mixed_load": {"login": 10, "foods": 30, "cart": 20},
  "arrival_vus": 25,
  "duration": "60s",
  "warmup": "10s",
  "runs": 3
}
```

Chạy đối chứng với `"mixed_load": {"foods": 30, "cart": 20}` và giữ nguyên các tham số còn lại. So sánh P95 Foods/Cart tại cùng tải thực gửi, kiểm tra thêm successful RPS và 429/503 của Login. Khi thay đổi số scenario, số tài khoản được cấp cũng thay đổi. Dùng cùng cấu hình mixed khi đối chiếu hai phiên bản ứng dụng.

#### Checkout + đọc (STT 16)

`mixed_load` hỗ trợ đồng thời `checkout` (chạy `per-vu-iterations`, 1 đơn mỗi VU) cùng `foods`/`cart` (`constant-arrival-rate`). Dùng [checkout-admission.json](configs/checkout-admission.json) làm cấu hình chẩn đoán tùy chọn; benchmark chính thức thực hiện ở STT 19.

```bash
python3 /kaggle/input/byteme-benchmark/runner.py \
  --config /kaggle/working/checkout-admission.json \
  --output /kaggle/working/checkout-admission
```

Chép file cấu hình mẫu vào `/kaggle/working/checkout-admission.json` trước khi chạy; thay đường dẫn dataset trong lệnh bằng dataset chứa JAR và bộ chạy đã đóng gói. Để đối chiếu tắt/bật admission, tạo bản sao cấu hình và chỉ đổi `ORDER_CHECKOUT_ADMISSION_ENABLED` thành `"false"`, giữ nguyên workload và các timeout.

- Giá trị `checkout: 200` là tổng số khách mua một lần; `foods: 200`, `cart: 100` là request/giây. `target_rps` chung trong `server.csv` chỉ cộng các scenario arrival-rate. Checkout là đợt hữu hạn, không dùng RPS trung bình cả bài mixed làm thông lượng Checkout duy trì.
- Đọc riêng latency/thông lượng của Foods và Cart, số Checkout thành công, `rejected_requests` và `error_code_counts` trong `summary.csv`. `503 CHECKOUT_OVERLOADED` là từ chối trước transaction; không tính là thành công.
- `checkout_waiting`, `checkout_queue_wait_count`, `checkout_queue_wait_avg_ms` trong `server.csv` báo hàng đợi và thời gian chờ trung bình giữa hai mẫu liên tiếp; timer gồm cả yêu cầu vào ngay hoặc bị từ chối ngay với thời gian chờ bằng 0. Để trống nếu metric không có hoặc thiếu mốc trước; không dùng MAX của timer vì có thể còn chứa warm-up.
- `mixed-correctness.json` đối chiếu đơn, dòng đơn, tồn kho và giỏ trước khi reset; `restore_checkout` kiểm tra dữ liệu và quyền truy cập giỏ sau reset. Tăng tải không bảo đảm cạn pool, và kiểm tra sau reset không đo thời gian phục hồi. Tình huống chủ động giữ hết connection, timeout và phục hồi được kiểm thử riêng trong `CheckoutAdmissionAndTimeoutIntegrationTest`. **Timeout HTTP không chứng minh transaction đã rollback.**

- `mixed.json` trong thư mục kết quả lưu kết quả k6 theo API. `summary.csv` có một dòng mỗi scenario với ngưỡng, độ trễ, mã lỗi và thông lượng riêng. `server.csv` ghi tài nguyên và SQL chung dưới tên `mixed`, tổng VU và tổng tốc độ mục tiêu. Các cột HTTP phía server theo route để trống khi chạy mixed.
- Với arrival-rate, `vus` là kích thước nhóm VU. `target_rps` là tốc độ yêu cầu, `target_iterations` bằng tốc độ nhân thời lượng theo giây. Đối chiếu `requests`, `rps` và `dropped_iterations`. Một iteration bị bỏ chưa gửi request, nên không tính là lỗi HTTP. `load_met=1` khi gửi đủ số lượng và không bỏ lượt. Nếu thiếu tải, `load_met=0` và `passed=False` dù mọi request thành công. Bài VU để trống mục tiêu và `load_met`. Báo cáo tổng hợp nhóm theo `target_rps` cho arrival-rate và `vus` cho VU.

### Đối chứng ghi giỏ

`cart_mode="shared"` cho mọi VU của `cart_write` dùng token và dòng món đầu tiên của cùng một giỏ. `"independent"` dùng giỏ riêng theo VU. Cả hai tạo cùng số khách và giỏ cho cùng cấu hình tải. Để chạy một tổ hợp, chọn `apis=("cart_write",)`, `cart_mode` và `cart_size` trong notebook.

Chạy cả 6 tổ hợp gồm hai chế độ với 1, 10, 50 món bằng CLI. Cờ này thay thế lựa chọn API, mixed và cấu hình giỏ, giữ nguyên executor, mức tải, thời lượng và số lượt. Mỗi tổ hợp có thư mục và báo cáo riêng.

```bash
python3 kaggle/dataset/benchmark/runner.py --config smoke.json --cart-matrix --output /tmp/byteme-cart
```

## Order listing và Checkout (P0.8)

Hai bài này được chọn riêng qua `apis`. Giữ `mixed_load={}` và build lại dataset cho cả hai phiên bản. Các ví dụ dưới đây dùng JSON cho `--config`. Notebook nhận các trường cùng tên.

### Đo danh sách đơn với dữ liệu lớn

```json
{
  "apis": ["orders", "foods"],
  "levels": [10, 50],
  "menu_extra": 1000,
  "order_count": 10000,
  "order_statuses": ["PENDING", "PENDING", "COMPLETED", "CANCELLED", "SHIPPING"],
  "order_page": 2,
  "order_size": 50,
  "order_status": "PENDING",
  "order_type": "DELIVERY"
}
```

- `menu_extra` và `order_count` là số món đang bán và số đơn thêm vào dữ liệu gốc. Mỗi đơn sinh thêm có một dòng món. Danh sách `order_statuses` lặp theo chu kỳ. Ví dụ trên tạo 40% đơn PENDING. Loại đơn luân phiên giữa các chu kỳ, riêng SHIPPING luôn là DELIVERY. Các đơn sinh thêm cùng thời điểm để kiểm tra thứ tự phụ theo ID.
- Tất cả VU của `orders` dùng tài khoản EMPLOYEE có sẵn. Khi để trống `order_status`, hàng đợi gồm PENDING, CONFIRMED, PROCESSING và SHIPPING. Có thể chọn từng trạng thái, kể cả COMPLETED và CANCELLED. `order_type` nhận chuỗi rỗng, DINE_IN hoặc DELIVERY. Hai bộ lọc kết hợp bằng AND.
- `order_page` bắt đầu từ 0, `order_size` từ 1 đến 100. Khi so sánh, thử size 10, 50, 100 với cùng dữ liệu và bộ lọc. k6 kiểm tra page, size, tổng số đơn khớp, ID theo thứ tự, chủ đơn, loại, trạng thái và tổng tiền. Trang vượt phạm vi phải rỗng.

### Đo Checkout đồng thời

```json
{
  "apis": ["checkout"],
  "levels": [10, 50],
  "cart_size": 3,
  "checkout_mode": "same",
  "warmup": "10s",
  "duration": "60s",
  "runs": 3
}
```

Chạy lại với `checkout_mode="distinct"` để so sánh với `"same"`. Hai cấu hình tạo cùng số khách, món, tồn kho và giỏ riêng. Ở chế độ `same`, mọi giỏ chứa cùng tập món. Ở chế độ `distinct`, các giỏ không trùng món. Mỗi món bổ sung cho Checkout có giá 50.000 và tồn kho ban đầu bằng hai lần số khách.

- Chạy riêng Checkout. Runner tự chọn `per-vu-iterations`. Mỗi VU gửi đúng một POST tạo đơn DINE_IN, thanh toán CASH. `levels` là số khách đồng thời. `warmup` và `duration` là thời gian tối đa cho mỗi đợt, vì đơn thành công làm rỗng giỏ. RPS của đợt ngắn không đại diện cho thông lượng duy trì. Bài này không dùng arrival-rate.
- k6 lưu ID khách và ID đơn thành công trong JSON từng đợt. Sau warm-up và sau đo, runner đối chiếu từng khách với MySQL trước khi reset. Kiểm tra đơn PENDING, chủ đơn, tên món, giá, số lượng, lượng tồn trừ theo từng món, giỏ đã mua, giỏ thất bại và dữ liệu đơn cũ.
- `checkout-<VU>-correctness.json` và `checkout-<VU>-warmup-correctness.json` lưu kết quả, gồm tồn kho dự kiến và thực tế khi lệch. `data_errors` đếm nhóm lỗi của đợt đo, lớn hơn 0 làm `passed=False`. `warmup_data_errors` báo riêng lỗi warm-up và không tính vào thống kê. Xem cả file chi tiết và các lượt riêng vì median có thể che lỗi chỉ xuất hiện ở một lượt.
- Khi phát hiện lỗi dữ liệu, runner lưu báo cáo rồi khôi phục dữ liệu trong schema tạm. Chỉ chạy tiếp khi checksum, giỏ và quyền đã được xác minh lại. Nếu không thể khôi phục, lượt chạy dừng với trạng thái `failed`.

## Kịch bản và kết quả (P0.4)

Ở chế độ VU mặc định, k6 chạy tuần tự từng API. Mặc định mỗi API được đo 60 giây tại từng mức 50, 200 và 500 VU trong mỗi lượt. Ba lượt lặp cho 9 phép đo trên mỗi API. Mỗi VU của 5 API mặc định nghỉ 100 ms sau từng yêu cầu. Hai API danh sách và tìm kiếm vẫn cho phép truy cập ẩn danh.

JWT được lưu trong thư mục tạm và tự xóa sau mỗi lượt. Khi so sánh hai phiên bản, build lại cả hai dataset với cùng bộ script và cùng cấu hình dữ liệu.

| Kịch bản | Yêu cầu |
| --- | --- |
| foods | GET /api/foods |
| search | GET /api/foods/search?q=phở |
| cart | GET /api/cart |
| login | POST /api/auth/token |
| cart_write | PUT /api/cart/items/{cartItemId} |
| orders | GET /api/orders |
| checkout | POST /api/orders |

Mặc định VU thứ N dùng tài khoản thứ N suốt lượt đo. Bài đăng nhập dùng email riêng của VU. Hai bài giỏ hàng dùng JWT đã cấp. Theo cấu hình mặc định, bài ghi chạy cuối và luân phiên số lượng 1 và 2 cho món có `foodId=1` theo `cartItemId` riêng của từng giỏ.

Kết quả cũ trong `phase2-baseline-510f641` và `local-510f641-vs-e9a4a81` dùng chung một giỏ. Khi so sánh hai phiên bản, giữ nguyên chế độ giỏ và kích thước giỏ.

### Phân loại request

Mỗi API có danh sách HTTP status thành công và hàm kiểm tra nội dung riêng trong `load.js`. Checkout yêu cầu 201, các API còn lại yêu cầu 200. k6 không theo redirect. Bài danh sách và tìm kiếm kiểm tra ID và thứ tự các món đang bán theo fixture. Bài đọc và ghi giỏ kiểm tra chủ giỏ, dòng món, món ăn và số lượng. Bài đăng nhập kiểm tra token Bearer, thời hạn và thông tin tài khoản.

Mỗi request thuộc đúng một trong ba nhóm sau trong `summary.csv` và file JSON của phép đo.

| Cột | Ý nghĩa |
|---|---|
| `successful_requests` | Đúng status và nội dung theo API |
| `rejected_requests` | HTTP 429 hoặc 503, kể cả khi không có JSON |
| `error_requests` | Mọi lỗi còn lại, gồm lỗi mạng, sai status, sai JSON và sai nội dung |
| `status_counts` | Số lần theo HTTP status, 0 khi chưa nhận được phản hồi HTTP |
| `error_code_counts` | Số lần theo mã lỗi cho cả lỗi và từ chối. Dùng trường `code` của ByteMe hoặc `HTTP_<status>`, `TRANSPORT_<mã k6>`, `INVALID_JSON`, `INVALID_BODY` |

Hai cột đếm theo mã là đối tượng JSON, đọc bằng `json.loads` trong Python. Tổng ba nhóm bằng `requests`. `rps` tính trên toàn bộ yêu cầu. `successful_rps` bằng `rps × successful_requests / requests`, dùng cùng khoảng thời gian đo thực tế của k6.

- `p50_ms`, `p90_ms`, `p95_ms`, `p99_ms`, `max_ms` tính trên toàn bộ yêu cầu. Các cột tương ứng có tiền tố `successful_` chỉ tính trên yêu cầu thành công, để trống trong CSV và ghi `null` trong JSON nếu không có mẫu.
- `failed` là tỷ lệ lỗi HTTP hoặc kết nối theo k6. `check_rate` là tỷ lệ thành công sau khi kiểm tra cả nội dung. HTTP 200 sai nội dung làm giảm `check_rate`.
- Giữ ngưỡng P95 chung dưới 500 ms, P99 chung dưới 1.200 ms, `failed < 0.01` và `check_rate > 0.99`. Không đạt ngưỡng trả mã k6 99, ghi `passed=False` và vẫn giữ kết quả. Lỗi script, thiếu số liệu hoặc số đếm không khớp làm lượt chạy `failed`. Dùng cùng phiên bản script để đo lại cả hai phía khi so sánh.

### Tài nguyên và biểu đồ

- `server.csv` ghi mốc `start`, các mẫu `sample` và mốc `end` cho từng API và mức tải. `timestamp` là giây Unix. `interval_s` đo khoảng thực tế từ mẫu trước bằng đồng hồ đơn điệu. `late_s` là độ trễ so với lịch, `missed_intervals` đếm số chu kỳ bỏ qua và `collection_s` đo thời gian thu thập. Notebook hiển thị riêng các dòng lỗi, mất mẫu hoặc có khoảng đo vượt chu kỳ hơn 10%.
- Linux `/proc` cung cấp PID, CPU và RSS (RAM thường trú tính bằng byte) của JVM, MySQL và k6. CPU 100% tương ứng một lõi logic, có thể vượt 100%. Không so trực tiếp với CPU chuẩn hóa từ Actuator trong kết quả cũ. Mốc đầu chưa có CPU, mốc cuối k6 đã thoát. Chạy lâu hơn một chu kỳ để có mẫu CPU của k6.
- Runner đọc PID MySQL từ `@@pid_file`, ghép với `@@datadir` nếu đường dẫn tương đối và kiểm tra tiến trình còn sống. Nếu file thiếu hoặc PID cũ, runner tìm trong `/proc` và chỉ chọn khi có đúng một tiến trình `mysqld` còn sống. Nếu có nhiều server hoặc MySQL chạy trong Docker, đặt `BENCHMARK_MYSQL_PID` bằng PID `mysqld` trong không gian tiến trình của runner. PID chỉ định sai bị báo lỗi, không tự chuyển sang tiến trình khác.
- Actuator cung cấp số luồng chờ kết nối Hikari, RPS và độ trễ trung bình của route. MySQL Performance Schema cung cấp số câu SELECT/INSERT/UPDATE/DELETE và thời gian trung bình trên schema của lượt đo. `http_interval_s` và `sql_interval_s` là khoảng thực tế giữa hai lần đọc thành công liên tiếp.
- Lỗi lấy mẫu ghi vào `errors` theo nguồn. Các nguồn còn lại vẫn được đo. Ô trống biểu thị thiếu dữ liệu hoặc đại lượng chưa tính được, ví dụ độ trễ trung bình khi không có sự kiện. Sau lỗi đọc bộ đếm, mẫu hợp lệ kế tiếp làm mốc mới.
- `load_test_report.png` so sánh P95 và RPS theo mức tải cho tất cả request và riêng nhóm thành công.

Báo cáo cũ trong `kaggle/results/phase1-baseline/` dùng commit `ed8be73` và gộp nhiều API. Dùng kết quả từ `510f641` với cùng kịch bản tách API làm mốc so sánh cho Pha 2.

Xem [kết quả local với 500 giỏ độc lập](../results/local-multi-510f641-vs-e9a4a81/README.md) cho hai bản `510f641` và `e9a4a81`.

## P1.11 — Chọn Hikari và Tomcat

Dùng một bản build Phase 2 cho toàn bộ phép đo trong cùng phiên Kaggle CPU.
Từ thư mục gốc repo, chuẩn bị dataset riêng theo hướng dẫn phía trên.
Hai file bổ sung điều phối phép đo, nằm ngoài danh sách checksum của runner.
Build phải có các thay đổi hiện tại, gồm BCrypt bulkhead và tối ưu Cart/Food/JDBC.
Kết quả `p11-9f84e25` chỉ là dữ liệu lịch sử cho bản trước các thay đổi đó.

```bash
bash kaggle/script/prepare-dataset.sh HEAD
cp kaggle/script/{pool_tuning.py,configs/baseline-20261215.json} kaggle/dataset/benchmark/
git rev-parse HEAD
```

Gắn dataset vào notebook, chạy ô cài đặt đầu tiên để có Java, MySQL, k6
và `DATASET_DIR`. Chạy ô sau thay cho các ô đo thông thường.

```python
# Dán commit đầy đủ từ git rev-parse HEAD khi chuẩn bị build, độc lập với dataset.
EXPECTED_REVISION = "<40 ký tự của commit cần đo>"
subprocess.run([
    sys.executable, str(DATASET_DIR / "pool_tuning.py"),
    "--dataset", str(DATASET_DIR),
    "--revision", EXPECTED_REVISION,
    "--protocol", str(DATASET_DIR / "baseline-20261215.json"),
    "--output", "/kaggle/working/p11",
], check=True)
```

Script đối chiếu revision của dataset trước khi chạy và kiểm tra từng manifest
với commit yêu cầu. Dataset cũ bị từ chối trước khi tạo kết quả tuning.

Dùng thư mục đầu ra mới cho mỗi lần chạy. Kịch bản `mixed-login-60` giữ
Foods 300, Cart 200, Login 60 request/giây với 100 VU cấp trước mỗi API,
cùng JAR, BCrypt và dữ liệu. Mỗi cấu hình đo 3 lượt, mỗi lượt warm-up 10 giây
rồi đo 60 giây, nghỉ 10 giây giữa các lượt.

1. Giữ Tomcat 200, so Hikari 4, 8, 12, 16 với 50.
2. Giữ Hikari đã chọn, so Tomcat 32, 64, 100 với 200. Dùng lại kết quả
   Tomcat 200 tương ứng ở bước 1. Tổng cộng 8 cấu hình, 24 lượt.

### Quy tắc chọn trước khi đo

Đây là ngưỡng thử nghiệm của P1.11. Với mỗi API, chia trung vị successful RPS,
p95 và p99 của request thành công cho trung vị tương ứng của đối chứng.
Loại cấu hình nếu có API giảm RPS quá 5%, tăng p95 hoặc p99 quá 10%,
tăng tổng lỗi, từ chối, dropped iterations hoặc giảm số lượt đạt tải.

Với từng lượt, tính chi phí CPU bằng tổng CPU trung bình của JVM và MySQL
chia tổng successful RPS. Lấy mức pending lớn nhất quan sát được trong lượt.
So trung vị các lượt và loại nếu chi phí CPU tăng quá 10% hoặc pending tăng
hơn 1. Báo CPU k6 riêng. Dừng chọn khi một lượt có dưới 80% mẫu định kỳ
dùng được cho bất kỳ chỉ số CPU hoặc pending nào.

Nếu một API không có request thành công trong bất kỳ lượt nào, giữ số đếm
lỗi/từ chối, ghi successful latency là `null` và loại cấu hình đó; các cấu hình
còn lại vẫn được đo. Chi phí CPU trên request thành công là `null` nếu cả lượt
không có request thành công. Nếu đối chứng thiếu mẫu thành công, vẫn thu đủ hai
bước nhưng ghi lựa chọn là `null` và không xuất `selected-config.json`.

Điểm mỗi API là `tỷ lệ RPS / sqrt(tỷ lệ p95 × tỷ lệ p99)`. Chọn cấu hình
đủ điều kiện có trung bình nhân điểm ba API cao nhất và đạt ít nhất 1,05.
Nếu không có, giữ đối chứng của bước đó. Khi `all_targets_met=false`,
kết quả chỉ cho biết hiệu năng tương đối dưới tải thử nghiệm.

- `plan.json` và bản sao script lưu cấu hình, ngưỡng và cách tính trước khi chạy.
- `raw/` giữ manifest, CSV, log và thống kê từng cấu hình, kể cả lượt trượt ngưỡng.
- `results.json` lưu số liệu theo API, CPU, pending và tình trạng lấy mẫu.
- `hikari.json` lưu quyết định bước 1. `selection.json` ghi cả hai lựa chọn và lý do loại.
  Script không tự thay đổi cấu hình ứng dụng.
- `selected-config.json` dùng lại được với `runner.py --config` để đo xác nhận.

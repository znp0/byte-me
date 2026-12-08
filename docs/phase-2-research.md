# Đề xuất kỹ thuật ByteMe pha 2

**Đề xuất giữ một ứng dụng Spring Boot với MySQL và tập trung vào hai kết quả có thể kiểm chứng.** Thứ nhất, giỏ hàng, tồn kho và trạng thái đơn luôn nhất quán khi nhiều yêu cầu chạy đồng thời. Thứ hai, nhóm có số đo theo từng API để tìm nút thắt và chứng minh mức cải thiện trên Kaggle CPU. Thêm migration có phiên bản để chạy lại cùng schema trên máy dev, MySQL kiểm thử và môi trường đo. [Đề bài pha 2](2026.md)

Phân tích dựa trên `master` tại `510f6415b6af535ceec77213f0b0c7d5082123f7`. Các điểm được xếp ưu tiên và ngưỡng nghiệm thu mới trong báo cáo là đề xuất. Số đo Kaggle bên dưới là kết quả đã lưu của pha 1.

## 1. Pha 1 đã có gì

| Khu vực | Hành vi hiện tại | Điểm cần cải thiện |
| --- | --- | --- |
| Kiến trúc | Controller → Service → Repository. Checkout gọi trực tiếp Cart và Food trong cùng giao dịch MySQL. ArchUnit kiểm tra các ranh giới Java. | Giữ giao dịch xuyên giỏ–món–đơn và đặt chi tiết khóa, JPQL/SQL trong repository. [Kiến trúc](architecture-single-restaurant.md) · [ArchitectureTest](../src/test/java/org/example/ArchitectureTest.java#L17) |
| Ghi dữ liệu | Checkout lấy món từ giỏ, trừ kho, lưu đơn và snapshot tên/giá, dọn giỏ. API hủy hoàn kho trong giao dịch cập nhật trạng thái. Các đường ghi chính đọc rồi sửa entity. | Bổ sung cơ chế phối hợp giao dịch trên giỏ, đơn và tồn kho. [Checkout](../src/main/java/org/example/service/OrderService.java#L34) · [Hủy đơn](../src/main/java/org/example/service/OrderService.java#L96) · [Tồn kho](../src/main/java/org/example/service/FoodService.java#L116) |
| Đọc dữ liệu | Danh sách đơn phân trang header, đọc chi tiết để dựng từng DTO và chạy thêm truy vấn đếm. Tìm món bằng chuỗi con trên tên hoặc mô tả. Giỏ đã tải món theo lô. | Đếm truy vấn theo cỡ trang, đo kế hoạch thực thi với dữ liệu đủ lớn rồi chọn truy vấn hoặc chỉ mục cần đổi. [OrderRepository](../src/main/java/org/example/repository/OrderRepository.java#L16) · [OrderDto](../src/main/java/org/example/dto/OrderDto.java#L18) · [FoodRepository](../src/main/java/org/example/repository/FoodRepository.java#L16) · [CartService](../src/main/java/org/example/service/CartService.java#L109) |
| Triển khai | Compose gắn `schema.sql` vào thư mục khởi tạo MySQL. Hibernate đặt `ddl-auto: none`. Test MySQL và Kaggle cũng nạp SQL riêng. | Dùng một chuỗi migration cho cài mới và nâng cấp dữ liệu đã có. [Compose](../compose.yaml#L11) · [Cấu hình](../src/main/resources/application.yml#L18) · [Kiểm thử MySQL](../src/test/java/org/example/OrderIntegrationTest.java#L42) |
| Hợp đồng API | JWT và filter áp quyền theo vai trò. Service áp quyền sở hữu. Swagger dùng OpenAPI viết tay. | Thêm kiểm tra hợp đồng khi đổi cách tải dữ liệu, mã lỗi hoặc cấu hình vận hành. [SecurityConfiguration](../src/main/java/org/example/config/SecurityConfiguration.java#L24) · [OpenAPI](../src/main/resources/static/openapi.yaml) |

Git đã có điểm xuất phát. `c55002a` gỡ các truy vấn khóa, cột `version`, một số ràng buộc và chỉ mục khi thu gọn pha 1. Commit cha `be8e228` có test checkout cùng giỏ, hai khách tranh tồn kho, thêm món lúc checkout và hủy đồng thời. Có thể tái sử dụng **ý định của các test cũ**, sau khi đối chiếu với hợp đồng OpenAPI và cấu trúc package hiện tại. `1ee1cbf` chuyển sang `package-by-layer`, còn `1d0a1fa` bổ sung ánh xạ tranh chấp khóa thành `409 CONCURRENT_UPDATE`. [Diff thu gọn pha 1](https://github.com/znp0/byte-me/commit/c55002a50f7a7c715d0c93d33b0099c715f83fea) · [Test ở phiên bản trước](https://github.com/znp0/byte-me/blob/be8e2289bac889fd0a6544620c7274eae255219c/src/test/java/org/example/OrderIntegrationTest.java) · [Ánh xạ lỗi hiện tại](../src/main/java/org/example/common/GlobalErrors.java#L65)

Ranh giới hiện tại phù hợp vì checkout cần một giao dịch xuyên ba nhóm nghiệp vụ. Tách giỏ, món và đơn thành các dịch vụ có database riêng sẽ buộc nhóm thiết kế thêm cơ chế phối hợp, bù trừ và xử lý gửi lại. Pha 2 có thể giải quyết mục tiêu đã xác định ngay trong một DB, giữ chi tiết lưu trữ trong repository và giữ các test phân tầng.

## 2. Ưu tiên cao nhất — giữ đúng dữ liệu khi ghi đồng thời

### Vì sao một giao dịch vẫn chưa đủ

`@Transactional` giúp lưu đơn, trừ kho và dọn giỏ cùng commit hoặc cùng rollback. Các giao dịch khác nhau vẫn có thể đọc cùng một trạng thái rồi ra quyết định dựa trên dữ liệu đã cũ. Ví dụ, hai checkout có thể đều thấy còn một suất và mỗi giao dịch đều ghi tồn kho về `0`. Số tồn kho cuối nhìn hợp lệ trong khi tổng số suất đã ghi vào các đơn có thể vượt số suất ban đầu. Khi hủy, kiểm tra trạng thái cũ và hoàn kho cũng phải được tuần tự hóa trên cùng đơn. Tùy thứ tự các lần đọc/ghi, kết quả có thể khác nhau. [Giới hạn pha 1](architecture-single-restaurant.md#sequence-uc13--tạo-đơn-hàng) · [Mô hình isolation của InnoDB](https://dev.mysql.com/doc/refman/8.4/en/innodb-transaction-isolation-levels.html)

### Phương án giao dịch

| Phương án | Độ phù hợp với ByteMe |
| --- | --- |
| **Khóa bi quan theo hàng trong MySQL** | Đề xuất triển khai đầu tiên. Có thể tái dùng entity, transaction, mã lỗi và repository hiện có. Các yêu cầu cùng sửa một giỏ, đơn hoặc món phải chờ nhau. Cần giữ giao dịch ngắn và đo thời gian chờ khi món bán chạy. |
| Khóa lạc quan với cột `version` | Phù hợp khi tranh chấp hiếm. Cần migration, xử lý xung đột và bảo đảm mọi thay đổi dòng giỏ đều làm đổi phiên bản của giỏ. Kiểm thử lại nếu phí chờ khóa ở phương án trên cao. |
| `UPDATE` có điều kiện trên tồn kho và trạng thái | Hữu ích nếu đo thấy trừ kho là điểm nóng. Giảm công đọc–ghi cho phần tồn kho, nhưng vẫn cần phối hợp với giỏ. Cần giữ chính xác `FOOD_NOT_FOUND`, `FOOD_UNAVAILABLE`, `INSUFFICIENT_STOCK` và snapshot tên/giá, đồng thời xử lý trạng thái entity trong JPA. |

Với khóa bi quan, dùng truy vấn repository có khóa ghi, ví dụ `@Lock(PESSIMISTIC_WRITE)` trên truy vấn theo khóa chính. Kiểm tra SQL thực tế và thời điểm khóa được lấy trong test MySQL. Khóa giỏ, đơn và món đều có phạm vi hẹp, ứng với dữ liệu từng giao dịch sửa. [Spring Data JPA — locking](https://docs.spring.io/spring-data/jpa/reference/3.5/jpa/locking.html) · [MySQL — locking reads](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)

### Thiết kế đề xuất

```text
Thêm / sửa / xóa dòng giỏ  → khóa theo chủ giỏ → đọc và ghi giỏ
Checkout                  → khóa theo chủ giỏ → đọc giỏ → khóa món tăng dần theo ID
                                                → trừ kho → lưu đơn và snapshot → dọn giỏ
Xác nhận / đổi trạng thái  → khóa đơn → kiểm tra trạng thái hiện tại → cập nhật
Hủy                       → khóa đơn → kiểm tra trạng thái → khóa món tăng dần theo ID
                                                → hoàn kho và ghi CANCELLED
Admin sửa / ngừng bán món → khóa món → đọc và cập nhật
```

1. **Giỏ hàng.** Dùng một hàng ổn định làm điểm khóa chung cho mọi luồng ghi giỏ và checkout. Có thể bắt đầu bằng hàng `users` của khách để xử lý cả trường hợp chưa có giỏ, với thứ tự lấy khóa nhất quán và test khóa ngoại. Phương án dùng hàng `carts` hẹp hơn, cần tạo giỏ nguyên tử khi thêm lần đầu và định nghĩa kết quả khi checkout đi cùng lúc với lần thêm đầu tiên. `GET /api/cart` tiếp tục là thao tác đọc và khách chưa có giỏ vẫn nhận danh sách rỗng. Với mọi phương án, đọc dòng giỏ sau khi đã lấy khóa. [CartService](../src/main/java/org/example/service/CartService.java#L28) · [Ràng buộc giỏ](../src/main/resources/db/schema.sql#L60)
2. **Đơn và vòng đời.** Khóa hàng `orders` trước khi đọc trạng thái cho mọi đường ghi, gồm cả `confirm`. Chỉ giao dịch chuyển trạng thái thành công sang `CANCELLED` thực hiện hoàn kho. Tiếp tục ghi trạng thái, mốc thời gian và tồn kho trong cùng giao dịch. [OrderService](../src/main/java/org/example/service/OrderService.java#L96)
3. **Món và tồn kho.** Checkout và hủy lấy khóa món theo thứ tự ID thực tế ở DB, trước các ghi phụ thuộc. Checkout lấy khóa món trước khi lưu `order_items`, vì thao tác ghi chi tiết còn kiểm tra khóa ngoại tới `foods`. Sắp thứ tự vòng lặp Java chỉ có ích khi nó thực sự quyết định thứ tự khóa. Tất cả thao tác sửa món, kể cả sửa metadata hoặc ngừng bán, phải dùng cùng quy ước. Giữ giá và tên snapshot từ bản ghi đã khóa. [Luồng pha 1](../src/main/java/org/example/service/OrderService.java#L54) · [Khóa ngoại](../src/main/resources/db/schema.sql#L105) · [MySQL — khóa do câu lệnh tạo ra](https://dev.mysql.com/doc/refman/8.4/en/innodb-locks-set.html) · [MySQL — xử lý deadlock](https://dev.mysql.com/doc/refman/8.4/en/innodb-deadlocks-handling.html)
4. **Đọc mới và xử lý tranh chấp.** Tránh đọc entity trước rồi mới khóa và dùng lại dữ liệu đã nạp. Nếu dùng hàng chủ giỏ làm điểm khóa, lấy nó trước truy vấn đọc thông thường đầu tiên của thao tác ghi. Giữ `409 CONCURRENT_UPDATE` khi giao dịch bị rollback vì deadlock hoặc hết thời gian chờ. Nếu số đo cho thấy cần retry, chỉ thử lại có giới hạn từ bên ngoài giao dịch vừa rollback và chạy lại toàn bộ use case. [MySQL — consistent reads](https://dev.mysql.com/doc/refman/8.4/en/innodb-consistent-read.html) · [GlobalErrors](../src/main/java/org/example/common/GlobalErrors.java#L65)

Hai yêu cầu sản phẩm có thể mở rộng phạm vi. Nếu Admin phải được cảnh báo khi gửi **giá trị tồn kho tuyệt đối dựa trên một màn hình cũ**, cân nhắc precondition theo phiên bản hoặc thao tác điều chỉnh theo số lượng chênh lệch. Nếu client cần **nhận lại cùng kết quả khi mất response sau commit**, thêm idempotency key theo khách và lưu kết quả cùng giao dịch. Khóa giỏ giúp hai giao dịch tiêu thụ cùng một giỏ một lần, còn việc trả lại kết quả của một request cũ đòi hỏi nhận diện request đó.

### Tiêu chí nghiệm thu trên MySQL

| Tình huống | Điều cần chứng minh |
| --- | --- |
| Nhiều khách mua cùng món | Tổng số suất bán không vượt tồn khả dụng. Tồn cuối khớp với số suất thực sự được đặt. |
| Hai checkout cùng giỏ | Một đơn được tạo cho tập dòng giỏ đó. Yêu cầu xử lý sau đọc trạng thái đã cập nhật. |
| Thêm món cùng lúc checkout, hoặc hai lần thêm đầu | Không mất số lượng. Món thêm thuộc đơn hoặc còn trong giỏ tùy thứ tự giao dịch. Chỉ có một giỏ cho khách. |
| Hủy đồng thời, hoặc xác nhận và hủy cùng lúc | Kết quả tương ứng với một thứ tự hợp lệ và kho được hoàn đúng một lần khi đơn đã hủy. |
| Admin sửa món đồng thời với checkout | Việc ghi từ entity cũ không làm mất cập nhật của giao dịch khác. Snapshot và trạng thái bán phù hợp thứ tự commit dưới khóa. |
| Lỗi giữa checkout | Đơn, dòng đơn, kho và giỏ rollback như hiện tại. |

Dùng từng giao dịch và kết nối riêng cho các worker test, điều phối bằng điểm đồng bộ có timeout và đọc lại DB sau khi commit. Kiểm tra bất biến nghiệp vụ thay vì chỉ mã HTTP. Test hiện có đã kiểm tra snapshot và rollback. Test `409 CONCURRENT_UPDATE` ở lớp web kiểm tra ánh xạ lỗi, còn giao dịch cạnh tranh cần chạy trên MySQL thật. [OrderIntegrationTest](../src/test/java/org/example/OrderIntegrationTest.java#L72) · [OrderWebTest](../src/test/java/org/example/OrderWebTest.java#L155)

## 3. Hiệu năng — đo trước khi chọn cách tối ưu

### Đọc lại baseline

Summary k6 ghi 18.029 request, 99,48 request/giây, 0% lỗi HTTP, p95 **8,55 giây** và p99 **10,02 giây**. README làm tròn hoặc ghi p95 là 8,56 giây. Hai ngưỡng 500 ms và 1.200 ms đều chưa đạt. Bốn thao tác được đo là xem món, tìm món, đọc giỏ và đăng nhập. Notebook dùng 50→200→500 VU, đăng nhập trong mỗi vòng, đọc một giỏ dùng chung và tăng quota đăng nhập cho bài đo. Vì vậy kết quả mô tả kịch bản hỗn hợp này, với cấu hình pool/thread riêng. [k6 summary](../kaggle/results/phase1-baseline/k6-summary.txt) · [README kết quả](../kaggle/results/phase1-baseline/README.md) · [Notebook](../kaggle/script/byteme_kaggle_benchmark.ipynb#L127)

README gắn JAR với `ed8be73`. Commit trên GitHub có cùng cây mã nguồn Git `e7c4825` với commit local `1d0a1fa`. Điều này xác định được mã nguồn tương ứng. Notebook lấy JAR đầu tiên tìm thấy trong dataset, còn kết quả lưu trong repo thiếu checksum để nối JAR, schema và seed đã chạy với bản build. Hai bản schema trong cây mã nguồn trên vẫn có `CHECK` trên `users`, nên câu “không có CHECK” trong README cần hiểu thận trọng. Dùng kết quả cũ làm bối cảnh và build lại đối chứng từ HEAD pha 1 `510f641` với SHA-256 cho các đầu vào. [Commit benchmark ghi nhận](https://github.com/znp0/byte-me/commit/ed8be73d4dc1dded87ab5666e7a82419aa281841) · [Schema tại commit benchmark](https://github.com/znp0/byte-me/blob/ed8be73d4dc1dded87ab5666e7a82419aa281841/kaggle/dataset/schema.sql#L16-L31) · [Cách notebook chọn dataset](../kaggle/script/byteme_kaggle_benchmark.ipynb#L23)

### Các giả thuyết có thể kiểm tra

| Đường chạy | Bằng chứng trong code | Đề xuất và phép đo |
| --- | --- | --- |
| `GET /api/orders` | Truy vấn một trang header, sau đó mapper đọc `Order.items` trên từng đơn và service chạy một truy vấn count. Đây là dấu hiệu có thể phát sinh N+1. | Đo số SQL theo cỡ trang 1, 20, 100. Nếu số query tăng theo số đơn, lấy trang header, tải chi tiết cho toàn bộ ID trong trang bằng một truy vấn và chạy count như hiện tại. Giữ `content`, `totalElements`, phạm vi quyền và thứ tự `createdAt DESC, id DESC`. Tránh phân trang trực tiếp trên kết quả join collection. Mục tiêu đề xuất là tối đa ba truy vấn dữ liệu cho trang có kết quả. [OrderService](../src/main/java/org/example/service/OrderService.java#L71) · [Entity Order](../src/main/java/org/example/entity/Order.java#L70) · [Hibernate — fetch join](https://docs.hibernate.org/orm/6.6/querylanguage/html_single/Hibernate_Query_Language.html#association-fetching) |
| Lọc đơn theo khách, trạng thái và loại | Query hiện gom bộ lọc tùy chọn vào các điều kiện `IS NULL OR`, kèm `status IN`, sort và count. Schema chưa có chỉ mục tổng hợp riêng cho cả bộ lọc và sort. | Dùng `EXPLAIN ANALYZE` trên dữ liệu phân bố giống thực tế. Thử `(user_id, created_at, id)` cho lịch sử khách và `(status, created_at, id)` cho truy vấn một trạng thái. Đo riêng hàng đợi nhiều trạng thái vì `IN` có thể vẫn cần sort. Chỉ tạo index cho đường đọc được cải thiện đủ để bù chi phí ghi và lưu trữ. [OrderRepository](../src/main/java/org/example/repository/OrderRepository.java#L16) · [MySQL — EXPLAIN ANALYZE](https://dev.mysql.com/doc/refman/8.4/en/explain.html) |
| `GET /api/foods/search` | Query `LOWER(...) LIKE '%q%'` trên tên và mô tả. Seed hiện nhỏ và notebook dùng một từ khóa cố định. | Đo menu lớn hơn, nhóm từ khóa có/không có kết quả và các biến thể tiếng Việt. Đánh giá lọc trạng thái/danh mục trước. Chỉ chuyển sang FULLTEXT khi chấp nhận hành vi tìm kiếm theo từ thay cho chuỗi con hiện tại. B-tree trên tên không tạo range scan cho một mẫu bắt đầu bằng `%`. [FoodRepository](../src/main/java/org/example/repository/FoodRepository.java#L16) · [MySQL — range optimization](https://dev.mysql.com/doc/refman/8.4/en/range-optimization.html) |
| `POST /api/auth/token` | Có truy vấn credential, so khớp BCrypt, kiểm tra tài khoản và ký RSA. Kịch bản cũ trộn tất cả với các lượt đọc. | Chạy workload login riêng và đo thời gian từng bước cùng CPU ứng dụng. Giữ cấu hình bảo mật khi đánh giá hiệu năng. Đo lại đường đọc với token chuẩn bị sẵn để định lượng phần chi phí của login. [LoginService](../src/main/java/org/example/service/LoginService.java#L23) · [Notebook — workload](../kaggle/script/byteme_kaggle_benchmark.ipynb#L145) |

Bắt đầu bằng Actuator đã có trong `pom.xml`. Thu HTTP theo route template và status, độ trễ p50/p95/p99, CPU/GC của JVM, connections đang dùng/chờ của Hikari, thời gian truy vấn, lock wait/deadlock của MySQL và số kết quả nghiệp vụ theo nhóm mã. Chỉ dùng nhãn có số giá trị giới hạn. Đọc metric từ môi trường nội bộ và giữ thông tin cá nhân, token ngoài metric/log. Dùng dữ liệu để phân biệt chờ pool, CPU cao và truy vấn chậm. [POM](../pom.xml#L37) · [Spring Boot 3.5 — Actuator metrics](https://docs.spring.io/spring-boot/3.5/reference/actuator/metrics.html)

### Thiết kế so sánh trên Kaggle

| Kịch bản | Câu hỏi cần trả lời |
| --- | --- |
| Chạy lại hỗn hợp 50→200→500 VU | Cùng workload lịch sử, pha 2 thay đổi throughput, p95/p99 và tỷ lệ lỗi bao nhiêu? |
| Đọc riêng và đăng nhập riêng | Độ trễ đến chủ yếu từ endpoint nào và tương quan với CPU, pool hay truy vấn ra sao? |
| Danh sách đơn có phân trang | Số query và độ trễ thay đổi thế nào khi tăng kích thước trang, số đơn và độ sâu trang? |
| Checkout/hủy với dữ liệu độc lập và dữ liệu có tranh chấp | Với cùng tốc độ cấp request, bao nhiêu giao dịch thành công, bao nhiêu bị từ chối theo nghiệp vụ, phải chờ khóa hay thất bại vì lỗi hệ thống? Các bất biến có đúng sau lượt chạy? |

Giữ cùng cấu hình CPU Kaggle, JDK, MySQL, k6, pool, thread và **cùng dữ liệu nghiệp vụ đầu vào**. Mỗi phiên bản dùng schema tương ứng. Chuẩn bị dữ liệu bằng phiên bản/seed cố định, tách warm-up, reset dữ liệu giữa các lượt có ghi và chạy lặp ít nhất ba lần mỗi cấu hình. Lưu commit, hash artifact, phiên bản dataset, số dòng, config hiệu dụng, summary và metric phía server. Dùng kịch bản VU cũ để so với lịch sử. Kịch bản đó chỉ ramp lên 500 VU rồi giảm, nên bài đo mới cần một giai đoạn tải ổn định. Thêm bài đo theo tốc độ cấp request để tránh việc mỗi VU tự giảm nhịp khi server chậm. Ghi số iteration bị bỏ và tách `409` kỳ vọng theo nghiệp vụ khỏi timeout, `5xx` và lỗi bất biến. [Grafana k6 — mô hình tải mở và đóng](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/open-vs-closed/)

Giữ ngưỡng lịch sử p95 < 500 ms, p99 < 1.200 ms và lỗi HTTP < 1% cho phép đo tương ứng. Nếu nhóm chưa đạt ngưỡng ở mức 500 VU, báo cáo mức tải cao nhất đạt cả ba và công bố số trước/sau tại cùng tải. Mỗi tối ưu cần số đo theo endpoint hoặc workload mà nó thay đổi, kể cả khi nó làm tăng latency vì phải bảo đảm tính đúng.

## 4. Schema, kiểm thử và triển khai

- **Migration.** Dùng Flyway với hỗ trợ MySQL. Với cài mới, phiên bản đầu tạo schema pha 1 chuẩn rồi áp các migration sau. Với database có dữ liệu, xác minh cấu trúc thật so với baseline trước khi đánh dấu phiên bản ban đầu. Backup và thử nâng cấp trên bản sao. Đưa cả Compose, Testcontainers và Kaggle về một đường migration. Giữ seed demo thành thao tác riêng và dùng Hibernate `validate` để phát hiện lệch ánh xạ khi khởi động. [Schema hiện tại](../src/main/resources/db/schema.sql#L1) · [Spring Boot 3.5 — database initialization](https://docs.spring.io/spring-boot/3.5/how-to/data-initialization.html)
- **Ràng buộc.** Sau khi rà dữ liệu cũ, thêm ràng buộc tối thiểu cho tồn kho không âm, số lượng dương và giá hợp lệ theo thực thể. Kiểm tra giới hạn của kiểu số khi hoàn kho và xử lý lỗi rõ ràng nếu tổng vượt giới hạn. Giữ cập nhật trạng thái và hoàn kho trong service. Các ràng buộc là một lớp bảo vệ dữ liệu, còn bất biến qua nhiều giao dịch cần test riêng. [Thiết kế DB hiện tại](database-design.md#quy-tắc-dữ-liệu) · [Hoàn kho](../src/main/java/org/example/service/FoodService.java#L127) · [DatabaseDesignTests](../src/test/java/org/example/DatabaseDesignTests.java)
- **Kiểm thử trước khi đóng gói.** CI chạy unit, MockMvc, ArchUnit và Testcontainers MySQL. Kiểm tra hai đường cài mới và nâng cấp từ snapshot pha 1 có dữ liệu, giữ lịch sử đơn và tổng tiền. Rà OpenAPI với response/mã lỗi thực tế, cập nhật mô tả các giới hạn checkout sau khi test đồng thời đạt. Dockerfile hiện build với `maven.test.skip=true`, vì vậy CI phải chạy bộ test trước bước tạo image. [Dockerfile](../Dockerfile#L7) · [OpenAPI checkout](../src/main/resources/static/openapi.yaml#L405)
- **Vận hành.** Compose có healthcheck cho MySQL, còn backend có endpoint Actuator health. Kiểm tra readiness của backend sau khi migration hoàn tất. Giữ bảo vệ route và kiểm tra quyền sở hữu khi thay đổi đường đọc. Chỉ khi cần nhiều replica mới lập thiết kế quota dùng chung và quy tắc tin cậy proxy, vì limiter hiện nằm trong từng tiến trình. [Compose](../compose.yaml#L15) · [SecurityConfiguration](../src/main/java/org/example/config/SecurityConfiguration.java#L24) · [LoginRateLimiter](../src/main/java/org/example/platform/security/LoginRateLimiter.java#L11)
- **Môi trường công khai.** Nếu pha 2 được triển khai ra ngoài môi trường demo, tách cấu hình mẫu, secret thật và quyền chạy migration. Quyết định Swagger có cần mở ở môi trường đó hay không, rồi xử lý các mục hardening Swagger được báo cáo cho phiên bản thực tế. Các endpoint hoặc trường mới cần được kiểm tra quyền theo vai trò và chủ sở hữu như API hiện tại. [Báo cáo bảo mật](security-report.md) · [Compose](../compose.yaml#L23)

## 5. Thứ tự triển khai đề xuất

| Ưu tiên | Đầu việc | Bằng chứng hoàn thành |
| --- | --- | --- |
| **P0 — Đối chứng** | Ghim baseline `510f641`, chuẩn hóa cách build và đo, thêm các bài đo chuyên biệt. | Một bộ kết quả pha 1 tái lập được với artifact, cấu hình và môi trường đã ghi nhận. |
| **P0 — Tính đúng** | Tuần tự hóa ghi giỏ, chuyển trạng thái đơn và cập nhật tồn kho. | Test đồng thời và rollback đạt trên MySQL. Số đơn, số dòng giỏ và tồn kho cuối đều đúng. |
| **P0/P1 — Nâng cấp schema** | Chốt baseline DB sớm. Áp migration trước khi đưa vào ràng buộc hoặc chỉ mục mới. | Cài mới và nâng cấp bản sao dữ liệu pha 1 cùng đạt, với schema và dữ liệu kiểm tra được. |
| **P1 — Hiệu năng** | Tối ưu danh sách đơn nếu xác nhận N+1, rồi chọn truy vấn/index hoặc đường nóng tiếp theo dựa trên metric. | SQL/query plan và số đo trước–sau theo endpoint, kiểm thử quyền và schema response đạt. |
| **P2 — Mở rộng theo số đo** | Cân nhắc idempotency key, cache, thay cơ chế tìm kiếm hoặc nhiều replica theo nhu cầu đã chứng minh. | Có yêu cầu nghiệp vụ hoặc số đo để định nghĩa giá trị và cách nghiệm thu từng thay đổi. |

Phạm vi đề xuất cho bản pha 2 đầu tiên là **đối chứng có thể chạy lại, giao dịch ghi an toàn, migration kiểm chứng được và một tối ưu có số đo rõ ràng**. Giữ các cải tiến này thành commit riêng để tách được tác động của từng thay đổi khi báo cáo.

Phân tích sử dụng mã nguồn, lịch sử trong clone, tài liệu kỹ thuật chính thức và kết quả benchmark đã lưu. Hiệu năng của phương án đề xuất và snapshot/schema thực tế của JAR benchmark cũ còn cần kiểm chứng bằng lượt chạy mới.

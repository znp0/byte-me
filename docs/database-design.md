# Database ByteMe

MySQL 8.4/InnoDB cho [UC01–UC18](Project%20KTPM.md), phục vụ một nhà hàng.
Schema được quản lý theo phiên bản bằng **Flyway** ([V1__baseline_schema.sql](../src/main/resources/db/migration/V1__baseline_schema.sql), [V2__add_data_integrity_constraints.sql](../src/main/resources/db/migration/V2__add_data_integrity_constraints.sql), [V3__add_order_listing_indexes.sql](../src/main/resources/db/migration/V3__add_order_listing_indexes.sql), [V4__add_food_catalog_indexes.sql](../src/main/resources/db/migration/V4__add_food_catalog_indexes.sql)), Hibernate bật `ddl-auto: validate` để phát hiện lệch cấu trúc khi khởi động; dữ liệu mẫu là một script riêng, tùy chọn.

Schema hiện sử dụng khóa chính, `NOT NULL`, giá trị mặc định, FK, UNIQUE cần cho nghiệp vụ và các ràng buộc `CHECK` trong MySQL trên `users`, `categories`, `foods`, `cart_items`, `orders`, `order_items` (không dùng cột generated hay view `order_totals`). Quy tắc luồng trạng thái, giữ/hoàn kho và kiểm tra đầu vào REST vẫn được thực thi song song ở tầng service và Bean Validation.

## Bảng và quan hệ

```mermaid
erDiagram
    users ||--o| carts : owns
    users ||--o{ orders : places
    users o|--o{ orders : confirms
    categories ||--o{ foods : classifies
    carts ||--o{ cart_items : contains
    foods ||--o{ cart_items : selected
    orders ||--o{ order_items : contains
    foods ||--o{ order_items : references
```

FK cho phép tạo header đơn trước chi tiết. Một đơn hợp lệ phải có ít nhất một
`order_items` trước khi commit; database chưa tự bắt buộc điều kiện này.

| Bảng | Dữ liệu và ràng buộc chính |
| --- | --- |
| `users` | Họ tên, email/SĐT unique, BCrypt hash; một vai trò `CUSTOMER`/`EMPLOYEE`/`ADMIN`; trạng thái `ACTIVE`/`INACTIVE`/`LOCKED` |
| `categories` | Tên, mô tả; unique `name` (`uq_categories_name`) |
| `foods` | Một danh mục, tên, mô tả, ảnh, giá, tồn kho, trạng thái `ACTIVE`/`INACTIVE`; unique `name` toàn menu (`uq_foods_name`) |
| `carts` | FK người dùng; `user_id` unique nên mỗi tài khoản có tối đa một giỏ |
| `cart_items` | FK giỏ (xóa giỏ cascade)/món; số lượng; unique `(cart_id, food_id)` |
| `orders` | FK chủ đơn/người xác nhận; loại đơn, thông tin bàn/giao hàng, phương thức, trạng thái và thời gian |
| `order_items` | FK đơn/món; snapshot tên, đơn giá, số lượng; unique `(order_id, food_id)` |

Định nghĩa đầy đủ: [V1__baseline_schema.sql](../src/main/resources/db/migration/V1__baseline_schema.sql), [V2__add_data_integrity_constraints.sql](../src/main/resources/db/migration/V2__add_data_integrity_constraints.sql), [V3__add_order_listing_indexes.sql](../src/main/resources/db/migration/V3__add_order_listing_indexes.sql) và [V4__add_food_catalog_indexes.sql](../src/main/resources/db/migration/V4__add_food_catalog_indexes.sql).

## Quy tắc dữ liệu

- Tên món/danh mục unique, không phân biệt hoa thường (collation `utf8mb4_0900_as_ci`),
  có phân biệt dấu. Với món, `FoodService` bỏ khoảng trắng đầu/cuối trước khi lưu và
  kiểm tra trùng tên (`existsByName`); danh mục chỉ được nạp từ `seed.sql`. Một món thuộc một danh mục và có một giá dùng cho
  cả hai loại đơn.
- Giá > 0 và tồn kho ≥ 0 được kiểm tra ở cả Bean Validation (`@Positive`, `@Min(0)`) khi Admin tạo/sửa món lẫn `CHECK` trong MySQL (`ck_foods_price`, `ck_foods_stock`, `ck_foods_status`, `ck_foods_name`). Số lượng giỏ/đơn > 0 và đơn giá snapshot > 0 cũng được chặn ở cả hai tầng (`ck_cart_items_quantity`, `ck_order_items_quantity`, `ck_order_items_price`, `ck_order_items_name`).
- `stock_quantity` là số suất còn có thể đặt, do Admin cập nhật. `ACTIVE` nhưng
  tồn kho bằng 0 nghĩa là đang bán nhưng hết suất. Thêm vào giỏ chưa giữ hàng;
  checkout trừ kho, hủy hợp lệ hoàn kho.
- Tiền dùng `DECIMAL(15,2)` và Java `BigDecimal`. Chưa có phí, thuế hoặc giảm giá.
- Không lưu tổng riêng trong `orders`. Tổng đơn tính từ snapshot chi tiết
  (`unit_price * quantity`), không lấy giá hiện tại trong `foods`; API trả
  `OrderDto.totalAmount`.
- Snapshot tên/giá món và thông tin phục vụ giữ lịch sử khi hồ sơ/menu thay đổi.
  Chi tiết đơn không được chỉnh sửa sau checkout; schema chưa tự cấm sửa/xóa snapshot.
- Timestamps dùng `DATETIME(6)` theo UTC.

Đọc tổng đơn bằng SQL:

```sql
SELECT o.id, o.status, COALESCE(SUM(oi.unit_price * oi.quantity), 0) AS total_amount
FROM orders o
LEFT JOIN order_items oi ON oi.order_id = o.id
GROUP BY o.id, o.status;
```

## Hình thức phục vụ

`order_type` bắt buộc ghi rõ, không có default. Cả `OrderService` lẫn `CHECK` trong MySQL (`ck_orders_type`, `ck_orders_payment_method`, `ck_orders_type_payment`, `ck_orders_fulfillment`) đều kiểm tra các tổ hợp sau:

| Loại đơn | Thông tin bắt buộc | Trường phải null | Thanh toán |
| --- | --- | --- | --- |
| `DINE_IN` | `table_number` không rỗng, tối đa 20 ký tự | Người nhận, SĐT, địa chỉ giao hàng | `CASH`, `BANK_TRANSFER` |
| `DELIVERY` | Người nhận, SĐT và địa chỉ không rỗng | `table_number` | `COD`, `BANK_TRANSFER` |

Số bàn là nhãn văn bản; chưa quản lý bàn/đặt chỗ. Phương thức thanh toán ghi nhận
lựa chọn, chưa xác nhận giao dịch thanh toán.

## Trạng thái đơn

Luồng chung: `PENDING → CONFIRMED → PROCESSING`.
Đơn tại chỗ đi tiếp `COMPLETED`; đơn giao hàng đi `SHIPPING → COMPLETED`.
`OrderService` cấm `SHIPPING` cho `DINE_IN`.

| Trạng thái | Người/thời điểm xác nhận | `cancelled_at` | `completed_at` |
| --- | --- | --- | --- |
| `PENDING` | Cả hai null | Null | Null |
| `CONFIRMED`, `PROCESSING`, `SHIPPING` | Cả hai bắt buộc | Null | Null |
| `COMPLETED` | Cả hai bắt buộc | Null | Bắt buộc |
| `CANCELLED` | Cả hai null hoặc cùng có giá trị | Bắt buộc | Null |

Các mốc không trước `created_at`; hủy/hoàn thành không trước xác nhận nếu có.
`OrderService` gán các mốc và kiểm tra bước chuyển; MySQL `CHECK` (`ck_orders_status`, `ck_orders_type_status`, `ck_orders_confirmation_pair`, `ck_orders_terminal_timestamps`, `ck_orders_status_timestamps`) bảo vệ tính hợp lệ của trạng thái, cặp xác nhận và nullability của các mốc thời gian ngay tại tầng dữ liệu (còn thứ tự bước chuyển, quyền và thứ tự thời gian theo đồng hồ ứng dụng do `OrderService` kiểm tra).
Khách chỉ hủy `PENDING`; nhân viên có thể hủy `PENDING`/`CONFIRMED`/`PROCESSING`.
Đơn hủy sau xác nhận giữ thông tin xác nhận.

## Toàn vẹn và xóa

FK dùng `RESTRICT` để bảo vệ dữ liệu liên quan; riêng xóa giỏ cascade các dòng giỏ.
`DELETE /api/foods/{id}` luôn chỉ chuyển món sang `INACTIVE` (xóa mềm), không xóa vật lý.
Hủy đơn cập nhật `CANCELLED`, giữ header và chi tiết.

Unique/FK không tự kiểm tra vai trò người xác nhận hoặc quyền sở hữu.
Checkout dùng một giao dịch chung cho đơn, chi tiết, kho và dọn giỏ; hủy dùng
một giao dịch chung cho trạng thái và hoàn kho. Vi phạm UNIQUE (ví dụ hai lần
thêm món đầu tiên đồng thời cùng tạo giỏ) trả `409 CONFLICT`.

Trên bảng `orders`, migration `V3` bổ sung 2 composite index giảm dần phục vụ `GET /api/orders` (`ORDER BY created_at DESC, id DESC`):
- `ix_orders_user_created (user_id, created_at DESC, id DESC)`: phục vụ lịch sử đơn của khách (quét xuôi không cần filesort), hỗ trợ `COUNT(*)` qua covering index và đáp ứng khóa ngoại `fk_orders_user` qua tiền tố `user_id` (gỡ index đơn cột `fk_orders_user` dư thừa).
- `ix_orders_status_created (status, created_at DESC, id DESC)`: phục vụ lọc theo trạng thái và hàng đợi nhân viên (quét phạm vi trạng thái đang xử lý thay vì full table scan) cùng covering index count theo trạng thái.
- Không thêm index thứ 3 `(user_id, status, created_at DESC, id DESC)` vì đo kiểm chứng trên 100.000 đơn cho thấy 2 index trên đã giữ thời gian đọc lọc kết hợp khách + trạng thái ở mức dưới 1 ms không cần sort, trong khi index thứ 3 làm tăng chi phí `INSERT`/`UPDATE status` và dung lượng lưu trữ.

Trên bảng `foods`, migration `V4` bổ sung 2 composite index phục vụ `GET /api/foods` và `GET /api/foods/search` (`ORDER BY id`):
- `ix_foods_category_status_id (category_id, status, id)`: lọc gọn món `ACTIVE` theo danh mục theo thứ tự `id` không cần sort, đồng thời đáp ứng khóa ngoại `fk_foods_category` qua tiền tố `category_id` (gỡ index đơn cột `fk_foods_category` dư thừa).
- `ix_foods_status_id (status, id)`: bỏ qua các món `INACTIVE` đã xóa mềm khi liệt kê hoặc tìm kiếm toàn thực đơn. Cả hai index đều không chứa `stock_quantity` nên không tạo chi phí ghi phụ cho checkout hay hoàn kho.
- `FoodRepository` tách nhánh truy vấn (bỏ `:categoryId is null or ...`) và bỏ hàm `LOWER()` dư thừa trên `name`/`description` (vì cột đã dùng collation `utf8mb4_0900_as_ci` không phân biệt hoa thường, có phân biệt dấu). Giữ cơ chế `LIKE '%q%' ESCAPE '!'` thay vì `FULLTEXT` để bảo toàn hợp đồng tìm chuỗi con, từ ngắn 1–2 ký tự tiếng Việt (`bò`, `gà`, `mì`) và escape ký tự đại diện (`%`, `_`, `!`).

### Giới hạn phase 1

Phase 1 không khóa hàng (`SELECT … FOR UPDATE`) và không dùng khóa lạc quan
(`version`). Vì vậy:

- Checkout đồng thời có thể bán vượt kho do lost update: hai giao dịch cùng đọc một
  tồn kho rồi cùng ghi `stock - qty`. `stock_quantity` không bị âm vì service kiểm tra
  `stock >= qty` trước khi ghi giá trị tuyệt đối.
- Hai yêu cầu hủy cùng một đơn chạy đồng thời có thể hoàn kho hai lần.
- Admin sửa món đồng thời với checkout có thể ghi đè tồn kho.

Các điểm này để dành cho phase 2 và là mục tiêu đo trước/sau cải tiến.

## Khởi tạo, nâng cấp (Flyway) và dữ liệu mẫu

[seed.sql](../src/main/resources/db/seed.sql) nạp 8 tài khoản, 6 danh mục, 18 món, 5 giỏ, 6 dòng giỏ,
8 đơn và 16 chi tiết. Có cả hai loại đơn và đủ sáu trạng thái.
Mật khẩu mẫu `ByteMeDemo!2026`, lưu BCrypt. Các đơn lịch sử có snapshot giá cũ.

Mọi môi trường (**Docker Compose**, **Local JVM**, **Testcontainers** và **Kaggle**) đều dùng chung một bộ migration Flyway trong `src/main/resources/db/migration/` (tự chạy khi backend khởi động, trước bước `hibernate.ddl-auto: validate`):
- **Cài mới (database rỗng):** Flyway chạy lần lượt `V1__baseline_schema.sql` (tạo 7 bảng nền Pha 1), `V2__add_data_integrity_constraints.sql` (thêm các ràng buộc `CHECK`), `V3__add_order_listing_indexes.sql` (thêm composite index liệt kê đơn), rồi `V4__add_food_catalog_indexes.sql` (thêm composite index liệt kê/tìm món), và ghi lịch sử vào `flyway_schema_history`.
- **Nâng cấp database Pha 1 đã có dữ liệu:** Với `spring.flyway.baseline-on-migrate: true` và `baseline-version: 1`, Flyway tự đánh dấu schema hiện hữu là baseline `V1` (không chạy lại `CREATE TABLE`) rồi chỉ áp tiếp `V2`, `V3` và `V4`, giữ nguyên dữ liệu, snapshot đơn hàng và tổng tiền.
- **Rà soát dữ liệu cũ trước khi nâng cấp lên `V2`:** Nếu database Pha 1 từng có dữ liệu vi phạm (ví dụ tồn kho âm hoặc số lượng ≤ 0), `V2` sẽ dừng ngay với lỗi MySQL `3819` (`Check constraint ... is violated`). Cần rà trước bằng SQL:

```sql
SELECT id, name, price, stock_quantity, status FROM foods WHERE price <= 0 OR stock_quantity < 0 OR CHAR_LENGTH(TRIM(name)) = 0 OR status NOT IN ('ACTIVE', 'INACTIVE');
SELECT id, cart_id, food_id, quantity FROM cart_items WHERE quantity <= 0;
SELECT id, order_id, food_name, unit_price, quantity FROM order_items WHERE unit_price <= 0 OR quantity <= 0 OR CHAR_LENGTH(TRIM(food_name)) = 0;
```

Seed chạy trong một giao dịch, chỉ dùng cho database rỗng và không tự nạp khi backend khởi động: chờ backend/Flyway tạo xong bảng (endpoint `/actuator/health` trả `UP`) rồi mới nạp `seed.sql` (chạy lại lần hai sẽ lỗi trùng khóa chính và rollback). Xem lệnh nạp seed trong [README](../README.md).

Chạy `./mvnw test` (cần Docker) để kiểm tra cả cài mới, nâng cấp từ schema Pha 1, phát hiện lệch schema (`ddl-auto: validate`) và ràng buộc dữ liệu trên MySQL 8.4 qua Testcontainers.

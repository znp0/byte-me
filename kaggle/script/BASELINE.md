# Đối chứng trước khi tối ưu

Cấu hình của đợt đối chứng đã hoàn tất: [baseline-20261215.json](configs/baseline-20261215.json).
Phase 1 dùng `510f641`, Phase 2 dùng `9f8f33a`. JAR, seed và script được khóa
bằng SHA-256 trong cấu hình; không thay workload hoặc ngưỡng sau khi xem kết quả.

Dùng lại kết quả này; sau mỗi cải tiến chạy kiểm thử chức năng liên quan,
chỉ benchmark giữa chừng khi cần. Cuối cùng so sánh Phase 1 với Phase 2 hoàn
chỉnh bằng bộ Kaggle gọn, cùng phiên và cấu hình. Không cần chạy lại toàn bộ
ma trận cho mỗi thay đổi. Các mục tiêu định lượng về bulkhead bên dưới là
phương án tham khảo ban đầu, không phải điều kiện bắt buộc sau mỗi cải tiến.

- Mỗi cấu hình lặp 3 lượt, warm-up 10 giây, cooldown 10 giây. Bài mặc định đo
  60 giây tại 50/200/500 VU; ma trận giỏ và danh sách đơn đo 30 giây.
  Riêng Checkout dùng giới hạn 60 giây cho cả đợt warm-up và đợt đo, tránh
  cắt ngang đợt 500 khách khi đang chờ khóa.
- Một JVM + MySQL + k6 trong mỗi phiên Kaggle CPU. Hai phiên bản chạy lần lượt,
  đổi thứ tự BEFORE/AFTER giữa các cấu hình. Các nhóm có thể chạy ở phiên riêng.
- Giữ JVM 2–6 GiB, Hikari 50, Tomcat 200. So sánh manifest trước khi gộp;
  không gộp dữ liệu khác máy, cấu hình, workload hoặc fixture.
- Giữ kết quả không đạt ngưỡng. Phân biệt lỗi ứng dụng với lỗi thực thi/fixture.
  Báo dropped iterations, số mẫu tài nguyên thiếu/chậm và CPU k6.
- Checkout là đợt mua hữu hạn; không coi RPS của nó là thông lượng duy trì.
- Mixed không Login có 200 tài khoản, mixed có Login có 300. Báo rõ khác biệt
  này; chỉ so sánh BEFORE/AFTER của cùng cấu hình như đối chứng chính.

Ngưỡng request hiện tại: p95 < 500 ms, p99 < 1.200 ms, HTTP lỗi < 1%,
check đúng nội dung > 99%; arrival-rate phải gửi đủ tải, không dropped iteration.
Đây là cờ đạt ngưỡng, không phải điều kiện để loại bỏ một số đo hợp lệ.

Tiêu chí thử bulkhead BCrypt sau này, chốt trước ở cấu hình JSON:

- Tại mixed Login 60 request/giây, median p95 của cả Foods và Cart giảm ít nhất
  20%; successful Login RPS giữ ít nhất 80% so với bản ngay trước cải tiến.
- Khi không có tải Login, successful RPS Foods/Cart giữ ít nhất 95%, median p95
  không tăng quá 10%. Không tăng lỗi ngoài dự kiến hoặc lỗi dữ liệu.
- Báo riêng 429/503. Ngưỡng k6 chung có thể không đạt khi chủ động từ chối quá tải;
  không gọi request bị từ chối là thành công hoặc dùng độ trễ đó thay cho request thành công.
- Dùng ít nhất 3 lượt và khoảng min–max; nếu dao động che mức cải thiện, đo thêm
  thay vì kết luận. Không đạt tiêu chí thì giữ cấu hình cũ hoặc ghi nhận đánh đổi
  để quyết định riêng; không đổi tiêu chí hồi tố.

`run-baseline-suite.py` xác minh artifact, chạy hai bên, thực thi hai ô báo cáo
của notebook gốc, lưu raw output và đóng gói bằng chứng. Kết quả ban đầu sẽ lưu
tại `kaggle/results/phase2-initial-20261215/` cùng hướng dẫn tái hiện.

Sau khi tải và giải nén các bundle nhóm vào thư mục kết quả tương ứng, chạy:

```bash
python3 kaggle/script/summarize-baseline.py kaggle/results/phase2-initial-20261215
```

Lệnh tạo `comparison.csv`, `telemetry.csv` và `validation.json`. Thiếu lượt,
khác artifact/config/môi trường/fixture hoặc lỗi dữ liệu Phase 2 làm kiểm tra
không đạt; các phép đo không đạt ngưỡng hiệu năng vẫn được giữ nguyên.

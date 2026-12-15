# Đối chứng trước tối ưu — Kaggle CPU, 15/12/2026

Ứng dụng: Phase 1 `510f641` và Phase 2 `9f8f33a`. Harness và protocol được chốt ở `59d5e1a`; chưa thêm bulkhead hay tối ưu hệ thống mới.

Kết quả có 240 phép đo, 40 tổ hợp so sánh; 3 lượt mỗi phía. Kiểm tra bằng chứng: **đạt**. Lỗi dữ liệu Phase 2: **0**.

Đợt này đã hoàn tất. Với phạm vi môn học, dùng lại các kết quả này và chỉ đo
bài liên quan khi thử cải tiến tiếp theo; không cần chạy lại toàn bộ ma trận.

Cấu hình, dataset, notebook điều phối và mã chạy được lưu trong [protocol/](protocol/). Các thư mục `reads`, `auth`, `cart`, `orders` chứa raw output, manifest, dữ liệu kiểm tra và PNG từ hai ô báo cáo notebook gốc. Mỗi nhóm có ZIP giữ toàn bộ log.

## Môi trường từng nhóm

| Nhóm | CPU | Quota CPU | Giới hạn RAM (GiB) |
|---|---|---:|---:|
| reads | Intel(R) Xeon(R) CPU @ 2.20GHz | 4.0 | 30.00 |
| auth | Intel(R) Xeon(R) CPU @ 2.20GHz | 4.0 | 30.00 |
| cart | Intel(R) Xeon(R) CPU @ 2.20GHz | 4.0 | 30.00 |
| orders | AMD EPYC 7B12 | 4.0 | 30.00 |

Mỗi cặp Phase 1/Phase 2 chạy lần lượt trong cùng một phiên. Các nhóm có thể được Kaggle cấp model CPU khác nhau; không dùng số liệu giữa hai nhóm như một thí nghiệm chỉ đổi workload.

## Kết quả chính tại 500 VU

| API | Successful RPS Phase 1 | Phase 2 | Successful p95 Phase 1 (ms) | Phase 2 (ms) |
|---|---:|---:|---:|---:|
| foods | 1171.06 | 1090.69 | 432.34 | 482.35 |
| search | 1377.02 | 1409.08 | 319.53 | 320.80 |
| cart | 965.49 | 942.40 | 494.33 | 519.29 |
| login | 27.24 | 27.11 | 19836.00 | 20544.95 |
| cart_write | 693.77 | 617.30 | 1207.47 | 1367.30 |

Giá trị trên là median của 3 lượt. Xem min/max, số mẫu thành công và mọi mức tải trong [comparison.csv](comparison.csv). Không coi median của các p95 là p95 gộp toàn bộ request.

## Mixed và quá tải Login

| Cấu hình | API | p95 thành công Phase 1 (ms) | Phase 2 (ms) | Đủ tải Phase 1 / Phase 2 (trong 3 lượt) |
|---|---|---:|---:|---:|
| mixed-without-login | cart | 220.06 | 250.38 | 2 / 0 |
| mixed-without-login | foods | 178.00 | 212.49 | 0 / 0 |
| mixed-login-30 | cart | 1839.16 | 1784.63 | 0 / 0 |
| mixed-login-30 | foods | 1754.70 | 1719.40 | 0 / 0 |
| mixed-login-30 | login | 5334.44 | 5741.20 | 0 / 0 |
| mixed-login-60 | cart | 2005.60 | 1755.77 | 0 / 0 |
| mixed-login-60 | foods | 1908.89 | 1773.34 | 0 / 0 |
| mixed-login-60 | login | 6358.48 | 5979.39 | 0 / 0 |

Mixed không Login có 200 tài khoản, mixed có Login có 300. Đối chứng chính là cùng cấu hình giữa hai phiên bản. Dropped iteration chưa gửi request; khi không đủ tải, không suy ra hệ thống đã xử lý được tốc độ mục tiêu.

## Checkout: tỷ lệ thành công và tính đúng dữ liệu

| Chế độ | Khách đồng thời | Phase 1: đơn thành công / yêu cầu | Phase 2 | Lỗi dữ liệu Phase 1 / Phase 2 (đợt đo) |
|---|---:|---:|---:|---:|
| checkout-same | 50 | 8 / 150 | 150 / 150 | 3 / 0 |
| checkout-same | 200 | 17 / 600 | 600 / 600 | 3 / 0 |
| checkout-same | 500 | 40 / 1500 | 1500 / 1500 | 3 / 0 |
| checkout-distinct | 50 | 150 / 150 | 150 / 150 | 0 / 0 |
| checkout-distinct | 200 | 600 / 600 | 600 / 600 | 0 / 0 |
| checkout-distinct | 500 | 1500 / 1500 | 1500 / 1500 | 0 / 0 |

Các số đếm cộng cả 3 lượt. Phase 1 có sai lệch tồn kho khi mua cùng món; không dùng độ trễ của ít đơn thành công để tuyên bố tốt hơn bản xử lý đủ các đơn. Chi tiết ở các file correctness JSON.

## Correctness và tính hợp lệ

- 84 phép đo Phase 2 không đạt ngưỡng k6. Đây là số đo được giữ lại, không tự động xem là lỗi bộ đo.
- Có 10 dòng tài nguyên báo lỗi, 0 chu kỳ bị bỏ qua. Chi tiết nguồn và khoảng lấy mẫu thực tế trong [telemetry.csv](telemetry.csv).
- Status/mã lỗi, successful RPS và latency thành công được báo riêng. Không dùng request bị từ chối để tuyên bố tăng thông lượng thành công.
- Checkout là đợt mua hữu hạn: đọc báo cáo correctness và số đơn thành công; không coi RPS đợt ngắn là thông lượng duy trì.
- [validation.json](validation.json) ghi kiểm tra artifact/config/môi trường/fixture và mọi lỗi bằng chứng. Môi trường từng nhóm nằm trong file này; không gộp các nhóm khác máy như cùng một phép đo.

## Tái hiện

1. Dùng hai dataset private trong [protocol/datasets.json](protocol/datasets.json), hoặc các gói ZIP đã build trong `kaggle/dataset/`.
2. Import notebook nhóm tương ứng ở `protocol/` trên Kaggle CPU; giữ cấu hình [baseline-20261215.json](protocol/baseline-20261215.json). Notebook nhóm dùng dataset protocol private và artifact từ notebook kiểm chứng đã hoàn tất.
3. Giải nén ZIP có sẵn trong từng thư mục nhóm rồi chạy lệnh dưới đây. `raw/`
   và `inputs/` đã có trong ZIP nên không lưu thêm bản trùng lặp trong Git.

```bash
python3 kaggle/script/summarize-baseline.py kaggle/results/phase2-initial-20261215
```

Các tiêu chí bulkhead tham khảo được ghi trong [BASELINE.md](../../script/BASELINE.md). So sánh với Phase 2 hiện tại chỉ cần khi muốn kiểm chứng riêng một thay đổi; mục tiêu cuối là Phase 1 so với Phase 2 hoàn chỉnh bằng bộ Kaggle gọn. Bảng ở đây không quy lợi ích cho một tối ưu đơn lẻ.

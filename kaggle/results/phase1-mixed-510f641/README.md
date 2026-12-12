# Mốc đo gộp bốn API trước tối ưu

[Notebook Kaggle v1, ngày 12/12/2026](https://www.kaggle.com/code/mtuong1031/byteme-mixed-baseline-510f641/versions/1) dùng JAR, schema và seed từ `510f641`, cùng SHA-256 với lượt đo tách API. Báo cáo Pha 1 ban đầu ghi commit `ed8be73`.

Mỗi vòng gọi danh sách món, tìm kiếm phở, đọc giỏ và đăng nhập rồi nghỉ 100 ms. Tải tăng lên 50 VU trong 30 giây, lên 200 trong 60 giây, lên 500 trong 60 giây rồi về 0 trong 30 giây.

| Tổng yêu cầu | RPS | P50 | P95 | P99 | Lỗi HTTP |
|---:|---:|---:|---:|---:|---:|
| 26.161 | 145,03 | 567,5 ms | 5,67 s | 8,01 s | 0% |

CSV gốc trên Kaggle ghi 6.540 yêu cầu cho mỗi API và một lần đăng nhập khởi tạo. Các phân vị tính trên toàn bộ lượt chạy. Ngưỡng P95 dưới 500 ms và P99 dưới 1.200 ms đều chưa đạt.

Để so sánh sau tối ưu, tạo dataset mới bằng `bash kaggle/script/prepare-dataset.sh <commit>` từ thư mục gốc repo. Sao chép notebook v1, thay input bằng dataset mới và chạy toàn bộ trên Kaggle CPU với cùng cấu hình. Đối chiếu `load_test_k6.js`, SHA-256 của schema và seed, sau đó so sánh `k6-summary.txt` giữa hai lượt.

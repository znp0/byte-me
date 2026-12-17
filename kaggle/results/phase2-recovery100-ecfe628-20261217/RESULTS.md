# Kết quả đối chứng cuối

**Bằng chứng khớp, nhưng có lỗi dữ liệu nghiệp vụ.** `ready=false` được giữ nguyên; chỉ so sánh hiệu năng sạch cho các kịch bản không có lỗi correctness.

36 manifest; 64 dòng API đã đối chiếu JSON k6. Lỗi correctness (kể cả warm-up): Phase 1 = 6, Phase 2 = 0.

Dấu *: lỗi correctness trong kịch bản; các con số HTTP được giữ để mô tả, không dùng như thông lượng nghiệp vụ đúng. Chi tiết từng kịch bản ở [case-validity.csv](case-validity.csv).

Các ô dưới là median [min–max] của 2 lượt, không phải percentile gộp của mọi request. P95 chỉ lấy request thành công; P99 lấy mọi request. P99 thành công có trong final-comparison.csv.

| Kịch bản / API | Successful RPS Phase 1 | Successful RPS Phase 2 | Successful p95 ms Phase 1 | Successful p95 ms Phase 2 | All p99 ms Phase 1 | All p99 ms Phase 2 |
|---|---:|---:|---:|---:|---:|---:|
| reads / foods | 599.29 [594.57–604.02] | 553.76 [511.41–596.12] | 109.47 [105.24–113.71] | 144.29 [114.51–174.08] | 143.68 [139.65–147.71] | 214.98 [161.43–268.54] |
| reads / search | 746.87 [738.23–755.52] | 793.70 [713.65–873.76] | 59.53 [55.80–63.27] | 55.48 [33.29–77.68] | 89.74 [82.98–96.50] | 91.71 [61.23–122.19] |
| reads / cart | 586.95 [565.38–608.53] | 782.16 [727.55–836.77] | 115.51 [104.55–126.46] | 63.51 [43.92–83.09] | 152.31 [134.12–170.49] | 105.84 [73.04–138.63] |
| login / login | 23.98 [23.91–24.05] | 9.47 [9.44–9.50] | 1060.41 [1043.73–1077.10] | 297.53 [287.49–307.57] | 1178.45 [1176.86–1180.03] | 254.07 [248.24–259.90] |
| cart-write / cart_write | 221.44 [216.78–226.10] | 316.40 [313.95–318.84] | 516.79 [513.22–520.37] | 324.53 [316.97–332.09] | 632.00 [628.46–635.54] | 423.16 [389.91–456.41] |
| orders-filtered / orders | 108.16 [108.04–108.28] | 169.64 [169.31–169.96] | 186.01 [183.56–188.46] | 70.37 [68.19–72.56] | 235.34 [234.95–235.72] | 118.99 [117.91–120.08] |
| mixed-without-login / cart | 100.01 [100.01–100.01] | 100.00 [99.98–100.01] | 22.48 [21.95–23.01] | 8.66 [8.06–9.25] | 46.23 [41.17–51.29] | 18.57 [16.04–21.11] |
| mixed-without-login / foods | 149.96 [149.94–149.99] | 149.98 [149.98–149.99] | 13.30 [13.11–13.49] | 7.65 [7.19–8.12] | 26.93 [26.20–27.66] | 16.74 [15.21–18.26] |
| mixed-login-30 / cart | 76.49 [76.10–76.88] | 99.49 [99.47–99.52] | 467.63 [459.66–475.61] | 30.86 [24.77–36.96] | 594.44 [578.06–610.82] | 76.86 [53.55–100.18] |
| mixed-login-30 / foods | 102.82 [102.30–103.33] | 149.23 [149.13–149.33] | 354.53 [344.96–364.10] | 26.34 [21.13–31.55] | 470.78 [444.79–496.78] | 67.49 [48.80–86.18] |
| mixed-login-30 / login | 14.41 [14.33–14.49] | 7.98 [7.76–8.20] | 2282.43 [2272.96–2291.91] | 358.16 [330.58–385.75] | 2398.44 [2359.47–2437.41] | 370.28 [342.49–398.07] |
| mixed-checkout / cart * | 48.71 [48.67–48.75] | 49.33 [49.20–49.46] | 373.24 [358.56–387.93] | 284.09 [278.63–289.54] | 725.64 [688.59–762.69] | 412.99 [401.74–424.25] |
| mixed-checkout / foods * | 32.74 [30.85–34.63] | 43.71 [43.38–44.04] | 443.04 [425.98–460.09] | 337.78 [332.68–342.88] | 945.82 [910.51–981.12] | 484.63 [458.83–510.44] |

## Checkout hữu hạn

Số khách mua một lần mỗi lượt: checkout-same: 100 khách, checkout-distinct: 100 khách, mixed-checkout: 40 khách. Báo số đơn thay cho RPS duy trì; thời lượng đo cấu hình: 20s.

| Kịch bản | HTTP 201 / đơn tạo Phase 1 | HTTP 201 / đơn tạo Phase 2 | Successful p95 ms Phase 1 | Successful p95 ms Phase 2 | All p99 ms Phase 1 | All p99 ms Phase 2 |
|---|---:|---:|---:|---:|---:|---:|
| checkout-same * | 3.00 [3.00–3.00] | 100.00 [100.00–100.00] | 1655.33 [1593.57–1717.09] | 7132.39 [6472.13–7792.64] | 1721.62 [1624.83–1818.41] | 7411.07 [6751.22–8070.92] |
| checkout-distinct | 100.00 [100.00–100.00] | 100.00 [100.00–100.00] | 1869.97 [1792.19–1947.76] | 2154.32 [2101.32–2207.32] | 1934.51 [1889.57–1979.45] | 2183.35 [2130.39–2236.31] |
| mixed-checkout * | 2.00 [2.00–2.00] | 40.00 [40.00–40.00] | 2158.17 [1967.71–2348.63] | 7281.06 [6775.44–7786.68] | 2358.61 [2007.59–2709.64] | 7569.43 [7094.44–8044.41] |

## Lỗi, từ chối và tải thiếu

Số đếm dưới cộng cả 2 lượt; không cộng request lỗi/từ chối vào successful RPS.

| Kịch bản / API | Bản | 429/503 | Lỗi khác | Dropped iterations | Đạt tải | Đạt ngưỡng | Mã lỗi (tổng) |
|---|---|---:|---:|---:|---:|---:|---|
| reads / foods | Phase 1 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| reads / search | Phase 1 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| reads / cart | Phase 1 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| reads / foods | Phase 2 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| reads / search | Phase 2 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| reads / cart | Phase 2 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| login / login | Phase 1 | 0 | 0 | 0 | không áp dụng | 0/2 | — |
| login / login | Phase 2 | 7222 | 0 | 0 | không áp dụng | 0/2 | AUTH_OVERLOADED: 7222 |
| cart-write / cart_write | Phase 1 | 0 | 0 | 0 | không áp dụng | 0/2 | — |
| cart-write / cart_write | Phase 2 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| orders-filtered / orders | Phase 1 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| orders-filtered / orders | Phase 2 | 0 | 0 | 0 | không áp dụng | 2/2 | — |
| checkout-same / checkout | Phase 1 | 0 | 194 | 0 | không áp dụng | 0/2 | CONCURRENT_UPDATE: 194 |
| checkout-same / checkout | Phase 2 | 0 | 0 | 0 | không áp dụng | 0/2 | — |
| checkout-distinct / checkout | Phase 1 | 0 | 0 | 0 | không áp dụng | 0/2 | — |
| checkout-distinct / checkout | Phase 2 | 0 | 0 | 0 | không áp dụng | 0/2 | — |
| mixed-without-login / cart | Phase 1 | 0 | 0 | 0 | 2/2 | 2/2 | — |
| mixed-without-login / foods | Phase 1 | 0 | 0 | 0 | 2/2 | 2/2 | — |
| mixed-without-login / cart | Phase 2 | 0 | 0 | 0 | 2/2 | 2/2 | — |
| mixed-without-login / foods | Phase 2 | 0 | 0 | 0 | 2/2 | 2/2 | — |
| mixed-login-30 / cart | Phase 1 | 0 | 0 | 815 | 0/2 | 0/2 | — |
| mixed-login-30 / foods | Phase 1 | 0 | 0 | 1731 | 0/2 | 0/2 | — |
| mixed-login-30 / login | Phase 1 | 0 | 0 | 609 | 0/2 | 0/2 | — |
| mixed-login-30 / cart | Phase 2 | 0 | 0 | 0 | 2/2 | 2/2 | — |
| mixed-login-30 / foods | Phase 2 | 0 | 0 | 0 | 2/2 | 2/2 | — |
| mixed-login-30 / login | Phase 2 | 881 | 0 | 0 | 2/2 | 0/2 | AUTH_OVERLOADED: 881 |
| mixed-checkout / cart | Phase 1 | 0 | 0 | 24 | 0/2 | 0/2 | — |
| mixed-checkout / checkout | Phase 1 | 0 | 76 | 0 | không áp dụng | 0/2 | CONCURRENT_UPDATE: 76 |
| mixed-checkout / foods | Phase 1 | 0 | 0 | 2666 | 0/2 | 0/2 | — |
| mixed-checkout / cart | Phase 2 | 0 | 0 | 0 | 2/2 | 2/2 | — |
| mixed-checkout / checkout | Phase 2 | 0 | 0 | 0 | không áp dụng | 0/2 | — |
| mixed-checkout / foods | Phase 2 | 0 | 0 | 2226 | 0/2 | 0/2 | — |

Tài nguyên: 234 mẫu, 0 mẫu có lỗi collector, 0 khoảng lấy mẫu bị bỏ lỡ. CPU/RSS của từng tiến trình, pending và queue có trong [resources.csv](resources.csv); metric thiếu được để trống, không thay bằng 0.

## Phạm vi kết luận

Đây là so sánh toàn bộ Phase 2 với Phase 1 trên một phiên CPU, với 2 lượt cho mỗi bản/kịch bản. Không quy chênh lệch cho một tối ưu đơn lẻ. Request bị 429/503 và dropped iterations được báo riêng; cần cân nhắc số Login/Checkout được nhận cùng độ trễ API đọc. Checkout là đợt hữu hạn; mẫu OS mỗi 5 giây có thể bỏ lỡ peak ngắn. Các kịch bản khác nhau có thể có menu/số tài khoản khác nhau; chỉ đối chiếu hai bản trong cùng kịch bản. Regression tính đúng và bảo mật cùng cấu hình/đánh đổi chi tiết nằm trong [README.md](README.md).

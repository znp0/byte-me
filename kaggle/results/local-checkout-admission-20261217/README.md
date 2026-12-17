# local-checkout-admission-20261217

Local paired comparison, sharing 4 CPU quota (affinity 0/2/4/6), 30 GiB RAM and zero swap.
Backend, MySQL, k6 and collectors ran together. This is not directly comparable to Kaggle RPS.

Before: `1c00afa127ad52b4f163fe32d1ce2ace3ed0ac7d`; after: `8998bf85505c588766ec9499ccd5f817d8ca37f0`.

| Case/API | Side | Successful RPS | Success p95 ms | Successful requests | Rejected | Errors | Dropped | Audit errors |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| distinct/checkout | before | 90.10 (88.30–93.28) | 455.51 (438.76–463.19) | 43.00 (42.00–47.00) | 157.00 (153.00–158.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| distinct/checkout | after | 167.27 (162.39–175.57) | 1091.83 (1013.97–1137.88) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| same/checkout | before | 50.98 (49.59–51.69) | 747.81 (742.85–775.99) | 41.00 (41.00–43.00) | 159.00 (157.00–159.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| same/checkout | after | 87.96 (79.55–88.57) | 2135.27 (2075.63–2340.47) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |

Values are median (min–max). Checkout successful counts describe finite purchase bursts, not sustained capacity.
All completed runs are retained, including threshold failures. `n/a` means a metric does not apply.

Backend regression: {'tests': 169, 'failures': 0, 'errors': 0, 'skipped': 0}.
See [experiment.json](experiment.json) for manifests and [raw.zip](raw.zip) for all raw results, audits and logs.

Decision: remove the admission gate. All three pairs accepted 200/200 purchases in both cases, with no request/audit errors. The old gate accepted median 41/200 (same foods) and 43/200 (distinct foods). Successful p95 increases because the new application processes the entire burst; this is not a latency win. DB timeouts and cart/stock locks remain unchanged.

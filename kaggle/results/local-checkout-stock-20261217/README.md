# local-checkout-stock-20261217

Local paired comparison, sharing 4 CPU quota (affinity 0/2/4/6), 30 GiB RAM and zero swap.
Backend, MySQL, k6 and collectors ran together. This is not directly comparable to Kaggle RPS.

Before: `0a7db01182de9724e4aac485a65f9f86e330408c`; after: `a65a8787af3fdb80380f9a96c4e1b644c06975d9`.

| Case/API | Side | Successful RPS | Success p95 ms | Successful requests | Rejected | Errors | Dropped | Audit errors |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| distinct/checkout | before | 162.87 (162.00–167.30) | 1127.68 (1118.48–1132.86) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| distinct/checkout | after | 200.02 (199.34–217.36) | 910.35 (849.01–913.44) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| same/checkout | before | 85.19 (69.79–88.39) | 2156.50 (2085.51–2656.29) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| same/checkout | after | 109.69 (108.74–110.76) | 1664.54 (1660.14–1684.50) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |

Values are median (min–max). Checkout successful counts describe finite purchase bursts, not sustained capacity.
All completed runs are retained, including threshold failures. `n/a` means a metric does not apply.

Backend regression: {'tests': 176, 'failures': 0, 'errors': 0, 'skipped': 0}.
See [experiment.json](experiment.json) for manifests and [raw.zip](raw.zip) for all raw results, audits and logs.

Decision: merge. Each of three pairs improved p95 with 200/200 purchases in both cases, no request errors/rejections, and no measurement or warm-up audit errors. Stock reservation reads ten foods in one ordered locking query instead of ten reads. Cart item order, server price snapshots, stock mutation and rollback remain unchanged.

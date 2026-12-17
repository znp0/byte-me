# local-checkout-clear-screen-20261217

Local paired comparison, sharing 4 CPU quota (affinity 0/2/4/6), 30 GiB RAM and zero swap.
Backend, MySQL, k6 and collectors ran together. This is not directly comparable to Kaggle RPS.

Before: `a65a8787af3fdb80380f9a96c4e1b644c06975d9`; after: `149ba91e45543eb626fd0e0e993834b91ed0da58`.

| Case/API | Side | Successful RPS | Success p95 ms | Successful requests | Rejected | Errors | Dropped | Audit errors |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| distinct/checkout | before | 193.40 (193.40–193.40) | 952.63 (952.63–952.63) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| distinct/checkout | after | 217.45 (217.45–217.45) | 865.44 (865.44–865.44) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| same/checkout | before | 103.38 (103.38–103.38) | 1786.72 (1786.72–1786.72) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |
| same/checkout | after | 105.63 (105.63–105.63) | 1759.16 (1759.16–1759.16) | 200.00 (200.00–200.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) |

Values are median (min–max). Checkout successful counts describe finite purchase bursts, not sustained capacity.
All completed runs are retained, including threshold failures. `n/a` means a metric does not apply.

Backend regression: {'tests': 178, 'failures': 0, 'errors': 0, 'skipped': 0}.
See [experiment.json](experiment.json) for manifests and [raw.zip](raw.zip) for all raw results, audits and logs.

Decision: **do not merge**. The one-pair screen reduced p95 only 1.54% for shared foods and 9.15% for distinct foods, below the 10% target. All purchases and audits passed, but fewer SQL statements did not establish enough runtime benefit to justify adding aggregate invalidation logic. The tested source remains a draft; no confirmation matrix was run.

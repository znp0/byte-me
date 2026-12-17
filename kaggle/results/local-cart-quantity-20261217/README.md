# local-cart-quantity-20261217

Local paired comparison, sharing 4 CPU quota (affinity 0/2/4/6), 30 GiB RAM and zero swap.
Backend, MySQL, k6 and collectors ran together. This is not directly comparable to Kaggle RPS.

Before: `8998bf85505c588766ec9499ccd5f817d8ca37f0`; after: `0a7db01182de9724e4aac485a65f9f86e330408c`.

| Case/API | Side | Successful RPS | Success p95 ms | Successful requests | Rejected | Errors | Dropped | Audit errors |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| cart-write/cart_write | before | 1173.60 (1159.00–1205.84) | 138.07 (121.03–141.55) | 70575.00 (69702.00–72517.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | n/a |
| cart-write/cart_write | after | 1379.54 (1372.98–1386.63) | 77.25 (74.36–78.82) | 82973.00 (82560.00–83374.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | n/a |

Values are median (min–max). Checkout successful counts describe finite purchase bursts, not sustained capacity.
All completed runs are retained, including threshold failures. `n/a` means a metric does not apply.

Backend regression: {'tests': 171, 'failures': 0, 'errors': 0, 'skipped': 0}.
See [experiment.json](experiment.json) for manifests and [raw.zip](raw.zip) for all raw results, audits and logs.

Decision: merge. Median successful RPS improved 17.55%, all three pairs improved, p95 fell 138.07 → 77.25ms, and no errors/rejections occurred. Integration tests verify three SQL statements and zero entity loads on the normal PUT path, with owner locking and transaction state preserved.

The separate [initial attempt](initial-attempt/README.md) retained full owner hydration and improved RPS by only 9.01%; those runs are not pooled with this candidate.

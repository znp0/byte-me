# local-bcrypt-removal-screen-20261217

Local paired comparison, sharing 4 CPU quota (affinity 0/2/4/6), 30 GiB RAM and zero swap.
Backend, MySQL, k6 and collectors ran together. This is not directly comparable to Kaggle RPS.

Before: `8998bf85505c588766ec9499ccd5f817d8ca37f0`; after: `8998bf85505c588766ec9499ccd5f817d8ca37f0`.

| Case/API | Side | Successful RPS | Success p95 ms | Successful requests | Rejected | Errors | Dropped | Audit errors |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| login/login | before | 20.85 (20.85–20.85) | 119.36 (119.36–119.36) | 629.00 (629.00–629.00) | 13223.00 (13223.00–13223.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | n/a |
| login/login | after | 42.73 (42.73–42.73) | 1307.30 (1307.30–1307.30) | 1309.00 (1309.00–1309.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | n/a |
| mixed-login/cart | before | 199.48 (199.48–199.48) | 4.10 (4.10–4.10) | 6000.00 (6000.00–6000.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | n/a |
| mixed-login/cart | after | 166.95 (166.95–166.95) | 605.56 (605.56–605.56) | 5255.00 (5255.00–5255.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 720.00 (720.00–720.00) | n/a |
| mixed-login/foods | before | 299.25 (299.25–299.25) | 3.46 (3.46–3.46) | 9001.00 (9001.00–9001.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | n/a |
| mixed-login/foods | after | 212.99 (212.99–212.99) | 559.28 (559.28–559.28) | 6704.00 (6704.00–6704.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 2261.00 (2261.00–2261.00) | n/a |
| mixed-login/login | before | 19.45 (19.45–19.45) | 115.30 (115.30–115.30) | 585.00 (585.00–585.00) | 1216.00 (1216.00–1216.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | n/a |
| mixed-login/login | after | 36.28 (36.28–36.28) | 3394.61 (3394.61–3394.61) | 1142.00 (1142.00–1142.00) | 0.00 (0.00–0.00) | 0.00 (0.00–0.00) | 667.00 (667.00–667.00) | n/a |

Values are median (min–max). Checkout successful counts describe finite purchase bursts, not sustained capacity.
All completed runs are retained, including threshold failures. `n/a` means a metric does not apply.

Backend regression: {'tests': 162, 'failures': 0, 'errors': 0, 'skipped': 0}.
See [experiment.json](experiment.json) for manifests and [raw.zip](raw.zip) for all raw results, audits and logs.

Decision: **do not merge**. This is a one-pair feature-flag screen on the same JAR, not confirmation of the cleaned-up JAR. Login-only throughput rose 20.85 → 42.73 successful RPS, but mixed Foods/Cart exceeded 500ms p95 (559/606ms) and dropped 2261/720 iterations. The removal source is retained as a tested draft; master keeps BCrypt isolation. No security work factor, dummy hash or rate limit was weakened.

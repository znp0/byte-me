# Short local paired measurements

Backend, MySQL, k6 and collectors share **one** container: 4 CPU quota,
CPU affinity `0,2,4,6`, 30 GiB memory, zero swap. The runner fails before
measurement if these limits differ. JVM uses 4 active processors, 2/6 GiB
heap, Hikari 50 and Tomcat 200. Compilation runs outside measurement.

Requires Docker, local k6 and two checksummed datasets built using the
existing benchmark preparation workflow. The first invocation builds a
tools image from MySQL 8.4, cached Maven/JDK 21, Python and the installed
k6 binary; subsequent experiments reuse it. MySQL starts once per experiment.
No host ports or network access are enabled during measurements.

```sh
bash kaggle/local/run.sh BEFORE_DATASET AFTER_DATASET NEW_OUTPUT checkout \
  --before-env '{"ORDER_CHECKOUT_ADMISSION_ENABLED":"true"}' \
  --after-env '{"ORDER_CHECKOUT_ADMISSION_ENABLED":"false"}'

# Confirmation, alternating before/after order, three pairs:
bash kaggle/local/run.sh BEFORE_DATASET AFTER_DATASET NEW_OUTPUT cart \
  --runs 3 --duration 60s --warmup 10s
```

Profiles: `checkout` (200 buyers, same/distinct foods, 10 items), `login`
(50 VU login; mixed login/foods/cart 60/300/200 arrivals/s), `cart` (200 VU,
10 independent items, alternating quantities), `smoke` (2 VU cart writes).
Checkout is one purchase per VU, with duration as the deadline, not a sustained
arrival workload. Every repetition starts a fresh application/database fixture.

`experiment.json` records actual versions, checksums, declared tuning delta,
cgroup limits, per-case manifests and median/min/max. `measurements.csv` and
per-run raw JSON, correctness reports, telemetry and logs are retained, including
threshold failures. Existing fixture/content/receipt audits remain enabled.
Queue metrics are skipped because the old application does not authorize them;
missing queue data must not be reported as zero. Resource/fixture/script changes
invalidate a comparison; only the declared app environment delta is permitted.

These are local comparisons with a Kaggle-sized resource budget. Different CPU,
disk and software versions prevent direct comparison with historical Kaggle RPS.
One pair is screening evidence, not a confirmed performance improvement.

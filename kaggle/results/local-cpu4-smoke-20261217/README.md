# Local CPU4 runner smoke

Paired smoke against the same frozen `1c00afa` application JAR. Two VUs, ten
cart items, one-second warm-up and two-second measurement. Both sides completed
with 32 successful requests, no errors or rejections. This verifies execution,
fixture reset, accounting and artifact comparison; it is not performance evidence.

Verified shared limits: 4 CPU quota, affinity 0/2/4/6, 30 GiB memory, zero swap.
MySQL, Java, k6 and collectors ran inside the same container. The host reports
20 logical CPUs; the measured processes can use only the recorded affinity/quota.

Harness regression: 67 tests passed. Per-run raw files and telemetry are in
[raw.zip](raw.zip); actual software versions and input hashes are recorded in
[experiment.json](experiment.json). Historical Kaggle results remain unchanged.

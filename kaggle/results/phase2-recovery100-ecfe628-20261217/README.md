# Kaggle comparison — at most 100 users

Phase 1 **510f641** versus current master **ecfe628**, measured in one Kaggle CPU session. No local benchmark measurements are included. [Báo cáo đầy đủ bằng tiếng Việt](RESULTS.md).

All **36 runs / 64 API measurements** completed (verified from every raw manifest/status; the periodic progress snapshot stops at35 and is retained unchanged); elapsed including setup: **44.9 minutes**. Two repetitions per revision/case; median and min–max are reported separately from pooled request percentiles.

The original saved version was QUEUED and its first draft was later closed after 45/54 runs. Reopening created an empty working directory; none of that data was recovered or pooled. This independent two-repetition recovery comparison ran in one new Kaggle CPU session through SDK/Jupyter, with checkpoints downloaded after each case/revision. The raw load/audit modules and two application JARs are unchanged. See [session.json](session.json), [job summary](job-summary.json) and [provenance](protocol/provenance.json).

## Reduced protocol

All nine case types are retained. Measurements last 20s, warm-up 10s, cooldown 3s. Reads/Cart PUT and standalone Checkout use 100 customers; Login/Orders use 25. Mixed read pools use 100 VUs total; mixed Login uses 90; mixed Checkout uses 40 one-time buyers plus two pools of 30 VUs. Orders has 1,000 generated orders, 100 extra foods and page size 20. Kaggle Intel Xeon 2.20GHz, 4 CPU quota/affinity and 30GiB RAM; Java21, MySQL8.0.46, k6 2.4.0. JVM: -Xms2g -Xmx6g; Hikari 50; Tomcat 200.

These numbers use a new reduced-load protocol and must not be directly combined with the previous 200-user Kaggle comparison or local measurements. The comparison measures the complete current application against Phase 1; it does not isolate each optimization.

## Conclusions

At this reduced load, median successful RPS improves for Cart PUT (+42.9%), filtered Orders (+56.8%) and Cart GET (+33.3%). Foods falls 7.6%; Search rises 6.3% with noticeable variation between its two repetitions. These are complete-application comparisons against Phase 1, not isolated gains from the latest three changes.

Login successful RPS falls 60.5% in the standalone case. The retained BCrypt bulkhead rejects excess login attempts: 8,103 `AUTH_OVERLOADED` responses across standalone/mixed Login measurements. Mixed Login read latency improves, but this does not establish an overall login throughput win.

Distinct-food Checkout creates all 100 orders per repetition on both revisions, while successful p95 rises from 1,870ms to 2,154ms (+15.2%). The other two Checkout cases have baseline stock errors and are excluded from clean performance claims. Current master has zero correctness audit errors, but 12/32 API measurements still fail at least one latency/success/load threshold.

## Main measurements

An asterisk marks a baseline correctness failure; those rows are descriptive HTTP observations, excluded from clean business-throughput comparisons.

| Case / API | Successful RPS before → after | Successful p95 ms before → after |
|---|---:|---:|
| reads / foods | 599.29 → 553.76 | 109.47 → 144.29 |
| reads / search | 746.87 → 793.70 | 59.53 → 55.48 |
| reads / cart | 586.95 → 782.16 | 115.51 → 63.51 |
| login / login | 23.98 → 9.47 | 1060.41 → 297.53 |
| cart-write / cart_write | 221.44 → 316.40 | 516.79 → 324.53 |
| orders-filtered / orders | 108.16 → 169.64 | 186.01 → 70.37 |
| mixed-without-login / cart | 100.01 → 100.00 | 22.48 → 8.66 |
| mixed-without-login / foods | 149.96 → 149.98 | 13.30 → 7.65 |
| mixed-login-30 / cart | 76.49 → 99.49 | 467.63 → 30.86 |
| mixed-login-30 / foods | 102.82 → 149.23 | 354.53 → 26.34 |
| mixed-login-30 / login | 14.41 → 7.98 | 2282.43 → 358.16 |
| mixed-checkout / cart * | 48.71 → 49.33 | 373.24 → 284.09 |
| mixed-checkout / foods * | 32.74 → 43.71 | 443.04 → 337.78 |

## Finite Checkout bursts

Checkout is one purchase per buyer. Report accepted orders, latency and persisted audits; these counts are not sustained checkout throughput.

| Case | Buyers | Accepted orders before → after (median) | Successful p95 ms before → after |
|---|---:|---:|---:|
| checkout-same * | 100 | 3.00 → 100.00 | 1655.33 → 7132.39 |
| checkout-distinct | 100 | 100.00 → 100.00 | 1869.97 → 2154.32 |
| mixed-checkout * | 40 | 2.00 → 40.00 | 2158.17 → 7281.06 |

## Evidence, correctness and failures

`evidence_valid=true`, `phase2_correctness_passed=true`, `ready=false`. Correctness audit failures, including warm-up: before **6**, after **0**. Cases excluded from clean business-throughput comparison: **checkout-same, mixed-checkout**. HTTP 201 alone does not prove correct stock accounting.

Current-master threshold failures: **12 / 32** API measurements. Threshold failures, 429/503 responses and dropped iterations are retained; they are not included in successful throughput. See [RESULTS.md](RESULTS.md), [case-validity.csv](case-validity.csv), [persisted audit index](correctness-audits.csv), [baseline stock example](phase1-stock-mismatch-example.json) and [final-validation.json](final-validation.json).

All CSV rows were reconstructed from original k6 JSON, including persisted checkout receipts and warm-up audits. Artifact/config/environment/fixture fingerprints are checked within each pair. Raw OS samples and collector errors are retained in [resources.csv](resources.csv). Short finite checkout bursts can finish between sampling intervals; missing metrics remain blank.

Backend regression: **176 tests**, zero failures/errors/skips; JAR checksum is recorded in [build.json](build.json). Harness: **69 tests**, plus **9 report tests**, all passing. [Regression evidence](regression-evidence.zip).

Only two repetitions are available. The runner intentionally does not generate its standard three-run aggregate; this report shows the two individual observations and their median/min-max as a limited comparison, not strong evidence of repeatability. All HTTP load and correctness audits ran on Kaggle; local processing only reconciles the downloaded files and draws plots. The exact executed recovery entry point and checkpoint suite are preserved under protocol.

## Reproduce and inspect

- [Raw Kaggle ZIP](recovery100.zip), [frozen protocol](protocol/recovery100-20261217.json), [reproduction notebook](protocol/recovery100.ipynb), [executed entry point](protocol/recovery-entrypoint.py).
- [Full report](RESULTS.md), [API plot](performance-comparison.png), [Checkout plot](checkout-comparison.png), [measurements](measurements.csv), [min–max comparison](final-comparison.csv).
- Extract recovery100.zip into recovery100/ under this directory, then run the summarize-final.py command recorded in protocol/provenance.json, adjusting local paths. Use the exact JARs from the private Kaggle dataset; do not mix measurements from other attempts.

Readable CSV/log copies use LF line endings and omit trailing log whitespace. Original measurement bytes remain in recovery100.zip; original controller/log copies are retained in [controller-evidence.zip](controller-evidence.zip). The controller websocket transcript ends before the final steps; the completed suite report, per-run statuses and downloaded ZIP are authoritative.

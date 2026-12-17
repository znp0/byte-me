"""Reconcile the final comparison with raw k6 JSON and export spread and resources."""
import argparse
from collections import Counter, defaultdict
import csv
import importlib.util
import json
import math
import os
from pathlib import Path
from statistics import median

import benchmark
from runner import Config

spec = importlib.util.spec_from_file_location("baseline_summary", Path(__file__).with_name("summarize-baseline.py"))
baseline = importlib.util.module_from_spec(spec)
spec.loader.exec_module(baseline)


def write_csv(path, rows):
    if rows:
        with path.open("w") as stream:
            # Checkout adds correctness columns that read/Login rows do not have.
            writer = csv.DictWriter(stream, fieldnames=list(dict.fromkeys(key for row in rows for key in row)))
            writer.writeheader()
            writer.writerows(rows)


def stats(values):
    return dict(samples=len(values), median=median(values) if values else None,
                min=min(values) if values else None, max=max(values) if values else None)


def qualification(measurements, issues):
    """Keep evidence integrity separate from an application's correctness failure."""
    by_case = defaultdict(lambda: dict(before=0, after=0))
    for row in measurements:
        by_case[row["case"]][row["revision"]] += (
            int(row.get("data_errors") or 0) + int(row.get("warmup_data_errors") or 0))
    return [dict(case=case, before_correctness_errors=errors["before"],
                 after_correctness_errors=errors["after"],
                 performance_comparison_eligible=not issues and not any(errors.values()))
            for case, errors in sorted(by_case.items())]


def reconcile(output, config):
    """Rebuild each CSV row from JSON, including persisted Checkout reconciliation."""
    rows = baseline.read_csv(output / "summary.csv")
    for row in rows:
        api = row["api"]
        load = config.mixed_load[api] if config.mixed_load else int(row["vus"] if api == "checkout" or not config.arrival else row["target_rps"])
        prefix = "mixed" if config.mixed_load else f"{api}-{load}" + ("rps" if config.arrival else "")
        raw = json.loads((output / (prefix + ".json")).read_text())
        raw = raw[api] if config.mixed_load else raw
        benchmark.validate_result(raw)
        warm = json.loads((output / (prefix + "-warmup.json")).read_text())
        warm = warm[api] if config.mixed_load else warm
        benchmark.validate_result(warm)
        if api == "checkout":
            for values in (raw, warm):
                receipts = values["receipts"]
                orders = [r["order"] for r in receipts if r["order"]]
                if (len(receipts) != load or len({r["user"] for r in receipts}) != load
                        or any(r["count"] != 1 for r in receipts)
                        or len(orders) != values["successful_requests"] or len(set(orders)) != len(orders)):
                    raise ValueError("Duplicate or missing Checkout receipts")
        raw.pop("receipts", None)
        if api == "checkout":
            for suffix, field in (("-correctness.json", "data_errors"),
                                  ("-warmup-correctness.json", "warmup_data_errors")):
                report = json.loads((output / (prefix + suffix)).read_text())
                raw[field] = len(report["errors"])
                if report["customers"] != load:
                    raise ValueError("Incorrect Checkout customer count")
                if not report["errors"] and (report["successful"] != report["created"]
                        or report["expected_items"] != report["actual_items"] or report["stock_deltas"]):
                    raise ValueError("Inconsistent Checkout correctness report")
                values = raw if field == "data_errors" else warm
                if report["successful"] != values["successful_requests"]:
                    raise ValueError("Checkout receipts differ from persisted orders")
        vus = load if api == "checkout" or not config.arrival else config.arrival_vus
        rebuilt = benchmark.result_row(api, dict(vus=vus, target=load), config, raw)
        for key, value in rebuilt.items():
            recorded = row[key]
            if isinstance(value, dict):
                equal = json.loads(recorded) == value
            elif type(value) is bool:
                equal = recorded == str(value)
            elif isinstance(value, (int, float)):
                equal = bool(recorded) and math.isclose(float(recorded), value, rel_tol=1e-12)
            else:
                equal = recorded == ("" if value is None else str(value))
            if not equal:
                raise ValueError(f"CSV differs from k6 JSON: {api}.{key}")
    return rows


def summarize(root, protocol_path):
    result = baseline.summarize(root, protocol_path)
    protocol = json.loads(protocol_path.read_text())
    issues = result["invalid_evidence"]
    measurements, resources = [], []
    environment = None
    manifest_count = 0
    correctness = dict(before=0, after=0)
    for group, cases in protocol["groups"].items():
        folder = root / group
        if not (folder / "suite-report.json").is_file():
            continue
        report = json.loads((folder / "suite-report.json").read_text())
        records = {(r["case"], r["revision"]): r for r in report["records"]}
        for case in cases:
            config = Config(**dict(protocol["common"], **case["config"]))
            for label in ("before", "after"):
                for repetition, relative in enumerate(records.get((case["name"], label), {}).get("outputs", []), 1):
                    output = (folder / relative).resolve()
                    if not output.is_relative_to(folder.resolve()):
                        raise ValueError("Output path escapes the evidence directory")
                    manifest = json.loads((output / "manifest.json").read_text())
                    manifest_count += 1
                    if environment is None:
                        environment = manifest["environment"]
                    if manifest["environment"] != environment:
                        issues.append(f"{case['name']}/{label}/{repetition}: environment differs across final cases")
                    try:
                        rows = reconcile(output, config)
                    except (ValueError, KeyError, FileNotFoundError) as error:
                        issues.append(f"{case['name']}/{label}/{repetition}: {error}")
                        continue
                    for row in rows:
                        measurements.append(dict(case=case["name"], revision=label, repetition=repetition,
                                                 output=str(output.relative_to(root.resolve())), **row))
                        correctness[label] += int(row.get("data_errors") or 0) + int(row.get("warmup_data_errors") or 0)
                    samples = baseline.read_csv(output / "server.csv")
                    for api in sorted({row["api"] for row in samples}):
                        selected = [r for r in samples if r["api"] == api]
                        resource = dict(case=case["name"], revision=label, repetition=repetition, api=api,
                                        samples=len(selected), error_samples=sum(bool(r["errors"]) for r in selected),
                                        missed_intervals=sum(int(r["missed_intervals"] or 0) for r in selected))
                        for metric in ("jvm_cpu_pct", "mysql_cpu_pct", "k6_cpu_pct", "jvm_rss_bytes",
                                       "mysql_rss_bytes", "k6_rss_bytes", "hikari_pending", "checkout_waiting",
                                       "checkout_queue_wait_avg_ms", "interval_s", "late_s"):
                            values = [float(r[metric]) for r in selected if r.get(metric)]
                            resource[metric + "_samples"] = len(values)
                            resource[metric + "_peak"] = max(values) if values else None
                        resources.append(resource)
    grouped = defaultdict(list)
    for row in measurements:
        grouped[(row["case"], row["api"], row["executor"], row["target_rps"] or row["vus"])].append(row)
    comparisons = []
    metrics = ("successful_rps", "successful_p95_ms", "successful_p99_ms", "p95_ms", "p99_ms", "rps",
               "successful_requests", "rejected_requests", "error_requests", "dropped_iterations")
    for (case, api, executor, load), rows in grouped.items():
        item = dict(case=case, api=api, executor=executor, load=load)
        for label in ("before", "after"):
            selected = [row for row in rows if row["revision"] == label]
            item[label + "_runs"] = len(selected)
            item[label + "_passed_runs"] = sum(row["passed"] == "True" for row in selected)
            for metric in metrics:
                for key, value in stats([float(row[metric]) for row in selected if row.get(metric)]).items():
                    item[f"{label}_{metric}_{key}"] = value
        comparisons.append(item)
    eligibility = qualification(measurements, issues)
    excluded = [row["case"] for row in eligibility if not row["performance_comparison_eligible"]]
    evidence_valid = not issues and manifest_count > 0 and bool(measurements)
    result.update(ready=evidence_valid and not any(correctness.values()), evidence_valid=evidence_valid,
                  phase2_correctness_passed=evidence_valid and correctness["after"] == 0,
                  performance_comparison_excluded_cases=excluded, manifests=manifest_count,
                  raw_measurements_reconciled=len(measurements), correctness_errors=correctness,
                  single_environment_verified=environment is not None and not any("environment differs" in i for i in issues))
    write_csv(root / "measurements.csv", measurements)
    write_csv(root / "final-comparison.csv", comparisons)
    write_csv(root / "resources.csv", resources)
    write_csv(root / "case-validity.csv", eligibility)
    (root / "final-validation.json").write_text(json.dumps(result, indent=2) + "\n")
    return result, comparisons


def plot(root, comparisons, excluded=()):
    os.environ.setdefault("MPLCONFIGDIR", "/tmp/byteme-matplotlib")
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    repetitions = "/".join(str(n) for n in sorted({int(row[label + "_runs"]) for row in comparisons for label in ("before", "after")}))
    for finite in (False, True):
        rows = [row for row in comparisons if (row["api"] == "checkout") == finite]
        if not rows:
            continue
        metrics = [("successful_requests" if finite else "successful_rps", "HTTP 201 / orders created" if finite else "Successful requests/s"),
                   ("successful_p95_ms", "Successful p95 (ms)"), ("p99_ms", "All requests p99 (ms)")]
        fig, axes = plt.subplots(1, 3, figsize=(19, max(5, len(rows) * 0.5)))
        for ax, (metric, title) in zip(axes, metrics):
            for offset, label, caption in ((-0.18, "before", "Phase 1"), (0.18, "after", "Phase 2")):
                values = [r[f"{label}_{metric}_median"] for r in rows]
                positions = [i + offset for i in range(len(rows))]
                xerr = [[v - r[f"{label}_{metric}_min"] if v is not None else 0 for r, v in zip(rows, values)],
                        [r[f"{label}_{metric}_max"] - v if v is not None else 0 for r, v in zip(rows, values)]]
                ax.barh(positions, [v if v is not None else float("nan") for v in values], height=0.34, xerr=xerr, label=caption, capsize=2)
            ax.set_yticks(range(len(rows)), [r["case"] + " / " + r["api"] +
                         (" *" if r["case"] in excluded else "") for r in rows])
            ax.invert_yaxis()
            ax.set_xlabel(title)
            ax.grid(axis="x", alpha=0.2)
        axes[0].legend()
        title = f"Median and min–max of {repetitions} repetitions" + ("; Checkout is a finite burst" if finite else "")
        if any(row["case"] in excluded for row in rows):
            title += "\n* Correctness failure: descriptive HTTP results; exclude from clean performance claims"
        fig.suptitle(title)
        fig.tight_layout()
        fig.savefig(root / ("checkout-comparison.png" if finite else "performance-comparison.png"), dpi=160)
        plt.close(fig)


def write_report(root, result, comparisons):
    def spread(row, label, metric):
        values = [row[f"{label}_{metric}_{key}"] for key in ("median", "min", "max")]
        return "—" if values[0] is None else f"{values[0]:.2f} [{values[1]:.2f}–{values[2]:.2f}]"

    repetitions = "/".join(str(n) for n in sorted({int(row[label + "_runs"]) for row in comparisons for label in ("before", "after")}))
    if result.get("evidence_valid", result["ready"]):
        status = "**Bằng chứng khớp; dữ liệu nghiệp vụ đạt ở cả hai bản.**" if result["ready"] else (
            "**Bằng chứng khớp, nhưng có lỗi dữ liệu nghiệp vụ.** `ready=false` được giữ nguyên; "
            "chỉ so sánh hiệu năng sạch cho các kịch bản không có lỗi correctness.")
    else:
        status = "**Chưa đủ bằng chứng hợp lệ; không dùng để kết luận hiệu năng.**"
    excluded = result.get("performance_comparison_excluded_cases", [])
    lines = ["# Kết quả đối chứng cuối", "", status, "",
             f"{result['manifests']} manifest; {result['raw_measurements_reconciled']} dòng API đã đối chiếu JSON k6. "
             f"Lỗi correctness (kể cả warm-up): Phase 1 = {result['correctness_errors']['before']}, "
             f"Phase 2 = {result['correctness_errors']['after']}.", "",
             "Dấu *: lỗi correctness trong kịch bản; các con số HTTP được giữ để mô tả, "
             "không dùng như thông lượng nghiệp vụ đúng. Chi tiết từng kịch bản ở [case-validity.csv](case-validity.csv).", "",
             f"Các ô dưới là median [min–max] của {repetitions} lượt, không phải percentile gộp của mọi request. "
             "P95 chỉ lấy request thành công; P99 lấy mọi request. P99 thành công có trong final-comparison.csv.", "",
             "| Kịch bản / API | Successful RPS Phase 1 | Successful RPS Phase 2 | Successful p95 ms Phase 1 | Successful p95 ms Phase 2 | All p99 ms Phase 1 | All p99 ms Phase 2 |",
             "|---|---:|---:|---:|---:|---:|---:|"]
    for row in comparisons:
        if row["api"] != "checkout":
            values = [spread(row, label, metric) for metric in ("successful_rps", "successful_p95_ms", "p99_ms") for label in ("before", "after")]
            lines.append("| " + row["case"] + " / " + row["api"] + (" *" if row["case"] in excluded else "") + " | " + " | ".join(values) + " |")
    checkout_loads = ", ".join(f"{row['case']}: {row['load']} khách" for row in comparisons if row['api'] == 'checkout')
    measured = baseline.read_csv(root / "measurements.csv") if (root / "measurements.csv").exists() else []
    durations = ", ".join(sorted({row["duration"] for row in measured}))
    lines += ["", "## Checkout hữu hạn", "",
              f"Số khách mua một lần mỗi lượt: {checkout_loads or 'không có'}. "
              f"Báo số đơn thay cho RPS duy trì; thời lượng đo cấu hình: {durations or 'xem protocol'}.", "",
              "| Kịch bản | HTTP 201 / đơn tạo Phase 1 | HTTP 201 / đơn tạo Phase 2 | Successful p95 ms Phase 1 | Successful p95 ms Phase 2 | All p99 ms Phase 1 | All p99 ms Phase 2 |",
              "|---|---:|---:|---:|---:|---:|---:|"]
    for row in comparisons:
        if row["api"] == "checkout":
            values = [spread(row, label, metric) for metric in ("successful_requests", "successful_p95_ms", "p99_ms") for label in ("before", "after")]
            lines.append("| " + row["case"] + (" *" if row["case"] in excluded else "") + " | " + " | ".join(values) + " |")
    lines += ["", "## Lỗi, từ chối và tải thiếu", "",
              f"Số đếm dưới cộng cả {repetitions} lượt; không cộng request lỗi/từ chối vào successful RPS.", "",
              "| Kịch bản / API | Bản | 429/503 | Lỗi khác | Dropped iterations | Đạt tải | Đạt ngưỡng | Mã lỗi (tổng) |",
              "|---|---|---:|---:|---:|---:|---:|---|"]
    grouped = defaultdict(list)
    for row in measured:
        grouped[(row["case"], row["api"], row["revision"])].append(row)
    for (case, api, label), rows in grouped.items():
        counts = [str(sum(int(r.get(metric) or 0) for r in rows))
                  for metric in ("rejected_requests", "error_requests", "dropped_iterations")]
        offered = f"{sum(r['load_met'] == '1' for r in rows)}/{len(rows)}" if any(r["load_met"] for r in rows) else "không áp dụng"
        passed = f"{sum(r['passed'] == 'True' for r in rows)}/{len(rows)}"
        codes = Counter()
        for row in rows:
            codes.update(json.loads(row["error_code_counts"]))
        details = ", ".join(f"{code}: {n}" for code, n in sorted(codes.items())) or "—"
        lines.append(f"| {case} / {api} | {'Phase 1' if label == 'before' else 'Phase 2'} | " + " | ".join([*counts, offered, passed, details]) + " |")
    telemetry = baseline.read_csv(root / "resources.csv") if (root / "resources.csv").exists() else []
    lines += ["", f"Tài nguyên: {sum(int(r['samples']) for r in telemetry)} mẫu, "
              f"{sum(int(r['error_samples']) for r in telemetry)} mẫu có lỗi collector, "
              f"{sum(int(r['missed_intervals']) for r in telemetry)} khoảng lấy mẫu bị bỏ lỡ. "
              "CPU/RSS của từng tiến trình, pending và queue có trong [resources.csv](resources.csv); "
              "metric thiếu được để trống, không thay bằng 0.", "",
              "## Phạm vi kết luận", "",
              f"Đây là so sánh toàn bộ Phase 2 với Phase 1 trên một phiên CPU, với {repetitions} lượt cho mỗi bản/kịch bản. "
              "Không quy chênh lệch cho một tối ưu đơn lẻ. Request bị 429/503 và dropped iterations được báo riêng; "
              "cần cân nhắc số Login/Checkout được nhận cùng độ trễ API đọc. "
              "Checkout là đợt hữu hạn; mẫu OS mỗi 5 giây có thể bỏ lỡ peak ngắn. "
              "Các kịch bản khác nhau có thể có menu/số tài khoản khác nhau; chỉ đối chiếu hai bản trong cùng kịch bản. "
              "Regression tính đúng và bảo mật cùng cấu hình/đánh đổi chi tiết nằm trong [README.md](README.md).", ""]
    if result["invalid_evidence"]:
        lines += ["## Lỗi bằng chứng", "", *["- " + issue for issue in result["invalid_evidence"]], ""]
    (root / "RESULTS.md").write_text("\n".join(lines))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--plots", action="store_true")
    args = parser.parse_args()
    result, comparisons = summarize(args.root, args.protocol)
    if args.plots:
        plot(args.root, comparisons, result["performance_comparison_excluded_cases"])
    write_report(args.root, result, comparisons)
    print(json.dumps(result, indent=2))
    raise SystemExit(0 if result["ready"] else 1)

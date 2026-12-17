"""Validate the frozen baseline evidence and produce per-case comparisons."""
import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import asdict
import hashlib
import json
from pathlib import Path
from statistics import median

import manifest
from runner import Config


def read_csv(path):
    with path.open() as stream:
        return list(csv.DictReader(stream))


def summarize(root, protocol_path):
    protocol = json.loads(protocol_path.read_text())
    measurements = []
    issues = []
    telemetry = []
    environments = {}
    current_data_errors = 0
    for group, cases in protocol["groups"].items():
        folder = root / group
        report_file = folder / "suite-report.json"
        if not report_file.is_file():
            issues.append(f"{group}: missing suite report")
            continue
        report = json.loads(report_file.read_text())
        frozen = folder / "inputs/protocol.json"
        if frozen.read_bytes() != protocol_path.read_bytes():
            issues.append(f"{group}: protocol drift")
        if report["protocol"] != protocol["id"] or report["group"] != group:
            issues.append(f"{group}: wrong suite identity")
        for name, digest in json.loads((folder / "inputs/sha256.json").read_text()).items():
            if hashlib.sha256((folder / "inputs" / name).read_bytes()).hexdigest() != digest:
                issues.append(f"{group}: changed input {name}")
        records = {(r["case"], r["revision"]): r for r in report["records"]}
        expected_records = {(case["name"], label) for case in cases for label in ("before", "after")}
        if records.keys() != expected_records or len(records) != len(report["records"]):
            issues.append(f"{group}: missing, duplicate or unexpected case records")
        for case in cases:
            expected = Config(**dict(protocol["common"], **case["config"]))
            pairs = {(api, load) for workload in expected.workloads for api, load in workload.items()}
            reference = None
            for label in ("before", "after"):
                record = records.get((case["name"], label), {})
                if not record.get("measurement_completed") or not record.get("plots_completed"):
                    issues.append(f"{case['name']}/{label}: incomplete execution or notebook reporting")
                    continue
                outputs = record["outputs"]
                if len(outputs) != expected.runs or len(set(outputs)) != expected.runs:
                    issues.append(f"{case['name']}/{label}: repetition count mismatch")
                for repetition, relative in enumerate(outputs, 1):
                    output = (folder / relative).resolve()
                    if not output.is_relative_to(folder.resolve()):
                        raise ValueError("Output path escapes the evidence directory")
                    if (output / "status.txt").read_text().strip() != "completed":
                        issues.append(f"{case['name']}/{label}/{repetition}: failed runner")
                    data = json.loads((output / "manifest.json").read_text())
                    if data["revision"] != protocol["artifacts"][label]["revision"] or data["sha256"] != protocol["artifacts"][label]["sha256"]:
                        issues.append(f"{case['name']}/{label}: artifact drift")
                    expected_config = json.loads(json.dumps(asdict(expected)))
                    # Frozen runs predating the local collector switch did not
                    # serialize it. Never excuse missing explicitly configured keys.
                    declared = dict(protocol["common"], **case["config"])
                    if "collect_checkout_queue" not in data["config"] and "collect_checkout_queue" not in declared:
                        expected_config.pop("collect_checkout_queue")
                    if data["config"] != expected_config:
                        issues.append(f"{case['name']}/{label}: configuration drift")
                    if reference is not None:
                        for change in manifest.differences(reference, data):
                            issues.append(f"{case['name']}/{label}/{repetition}: {change}")
                    else:
                        reference = data
                    environments[group + "/" + label] = data["environment"]
                    rows = read_csv(output / "summary.csv")
                    column = "target_rps" if expected.arrival else "vus"
                    found = {(row["api"], int(row[column] or row["vus"])) for row in rows}
                    if found != pairs or len(found) != len(rows):
                        issues.append(f"{case['name']}/{label}/{repetition}: incomplete measurements")
                    for row in rows:
                        measurements.append(dict(group=group, case=case["name"], revision=label,
                                                 repetition=repetition, output=relative, **row))
                        if label == "after":
                            current_data_errors += int(row.get("data_errors") or 0) + int(row.get("warmup_data_errors") or 0)
                    if not (output / "load_test_report.png").is_file():
                        issues.append(f"{case['name']}/{label}/{repetition}: missing notebook PNG")
                    samples = read_csv(output / "server.csv")
                    errors = Counter(error for row in samples for error in row["errors"].split(";") if error)
                    cpu = [float(row["mysql_cpu_pct"]) for row in samples if row["mysql_cpu_pct"]]
                    rss = [int(row["mysql_rss_bytes"]) for row in samples if row["mysql_rss_bytes"]]
                    if not cpu or not rss:
                        issues.append(f"{case['name']}/{label}/{repetition}: no MySQL resource samples")
                    telemetry.append(dict(group=group, case=case["name"], revision=label, repetition=repetition,
                                          samples=len(samples), mysql_cpu_samples=len(cpu), mysql_rss_samples=len(rss),
                                          error_samples=sum(bool(r["errors"]) for r in samples),
                                          errors=json.dumps(dict(errors), sort_keys=True),
                                          missed_intervals=sum(int(r["missed_intervals"] or 0) for r in samples),
                                          max_interval_s=max((float(r["interval_s"]) for r in samples if r["interval_s"]), default=0)))
    groups = defaultdict(lambda: defaultdict(list))
    for row in measurements:
        groups[(row["case"], row["api"], row["executor"], row["target_rps"] or row["vus"])][row["revision"]].append(row)
    comparisons = []
    for (case, api, executor, load), values in groups.items():
        result = dict(case=case, api=api, executor=executor, load=load)
        for label in ("before", "after"):
            rows = values[label]
            result[label + "_runs"] = len(rows)
            result[label + "_passed_runs"] = sum(r["passed"] == "True" for r in rows)
            for metric in ("successful_rps", "successful_p95_ms", "p95_ms", "p99_ms", "rps"):
                numbers = [float(row[metric]) for row in rows if row.get(metric)]
                result[f"{label}_{metric}_samples"] = len(numbers)
                for stat, fn in (("median", median), ("min", min), ("max", max)):
                    result[f"{label}_{metric}_{stat}"] = fn(numbers) if numbers else None
            for metric in ("requests", "successful_requests", "error_requests", "rejected_requests", "dropped_iterations", "data_errors", "warmup_data_errors"):
                result[label + "_" + metric] = sum(int(row.get(metric) or 0) for row in rows)
            result[label + "_load_met_runs"] = sum(row.get("load_met") == "1" for row in rows) if "arrival" in executor else None
            statuses, codes = Counter(), Counter()
            for row in rows:
                statuses.update(json.loads(row["status_counts"]))
                codes.update(json.loads(row["error_code_counts"]))
            result[label + "_status_counts"] = json.dumps(dict(statuses), sort_keys=True)
            result[label + "_error_code_counts"] = json.dumps(dict(codes), sort_keys=True)
        a, b = result["before_successful_rps_median"], result["after_successful_rps_median"]
        result["successful_rps_change_pct"] = 100 * (b / a - 1) if a and b is not None else None
        comparisons.append(result)
    for filename, rows in (("comparison.csv", comparisons), ("telemetry.csv", telemetry)):
        if rows:
            with (root / filename).open("w") as stream:
                writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
                writer.writeheader()
                writer.writerows(rows)
    result = dict(protocol=protocol["id"], ready=not issues and current_data_errors == 0,
                  measurement_rows=len(measurements), comparison_rows=len(comparisons),
                  invalid_evidence=issues, phase2_correctness_errors=current_data_errors,
                  environments=environments,
                  phase2_threshold_failures=sum(r["revision"] == "after" and r["passed"] != "True" for r in measurements))
    (root / "validation.json").write_text(json.dumps(result, indent=2) + "\n")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--protocol", type=Path, default=Path(__file__).parent / "configs/baseline-20261215.json")
    args = parser.parse_args()
    result = summarize(args.root, args.protocol)
    print(json.dumps(result, indent=2))
    raise SystemExit(0 if result["ready"] else 1)

import csv
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import benchmark
from runner import Config

spec = importlib.util.spec_from_file_location("final_summary", Path(__file__).with_name("summarize-final.py"))
summary = importlib.util.module_from_spec(spec)
spec.loader.exec_module(summary)


class FinalSummaryTests(unittest.TestCase):
    def test_baseline_correctness_failure_only_excludes_its_own_case(self):
        rows = [dict(case="reads", revision="before"), dict(case="reads", revision="after"),
                dict(case="checkout", revision="before", data_errors="1", warmup_data_errors="1"),
                dict(case="checkout", revision="after", data_errors="0", warmup_data_errors="0")]
        values = {row["case"]: row for row in summary.qualification(rows, [])}
        self.assertTrue(values["reads"]["performance_comparison_eligible"])
        self.assertFalse(values["checkout"]["performance_comparison_eligible"])
        self.assertEqual(values["checkout"]["before_correctness_errors"], 2)
        self.assertEqual(values["checkout"]["after_correctness_errors"], 0)

    def test_evidence_failure_never_becomes_an_eligible_comparison(self):
        values = summary.qualification([dict(case="reads", revision="before")], ["artifact drift"])
        self.assertFalse(values[0]["performance_comparison_eligible"])

    def fixture(self, output, checkout=False):
        api = "checkout" if checkout else "foods"
        config = Config(apis=[api], levels=[2], duration="1s", warmup="1s")
        raw = dict(thresholds_passed=True, requests=2, successful_requests=2,
                   rejected_requests=0, error_requests=0, dropped_iterations=0,
                   rps=2.0, successful_rps=2.0, check_rate=1.0, failed=0.0,
                   status_counts={"201" if checkout else "200": 2}, error_code_counts={})
        for key in ("p50_ms", "p90_ms", "p95_ms", "p99_ms", "max_ms"):
            raw[key] = raw["successful_" + key] = 10.0
        if checkout:
            raw["receipts"] = [dict(user=1, order=11, count=1), dict(user=2, order=12, count=1)]
        for suffix in (".json", "-warmup.json"):
            (output / (api + "-2" + suffix)).write_text(json.dumps(raw))
        if checkout:
            report = dict(customers=2, successful=2, created=2, expected_items=4,
                          actual_items=4, stock_deltas={}, errors=[])
            for suffix in ("-correctness.json", "-warmup-correctness.json"):
                (output / (api + "-2" + suffix)).write_text(json.dumps(report))
            raw.pop("receipts")
            raw.update(data_errors=0, warmup_data_errors=0)
        row = benchmark.result_row(api, dict(vus=2, target=2), config, raw)
        self.write_row(output, row)
        return config, row

    def write_row(self, output, row):
        with (output / "summary.csv").open("w") as stream:
            writer = csv.DictWriter(stream, fieldnames=row)
            writer.writeheader()
            writer.writerow({key: json.dumps(value) if isinstance(value, dict) else value for key, value in row.items()})

    def test_reconcile_rejects_csv_drift_even_when_request_counts_still_balance(self):
        with TemporaryDirectory() as tmp:
            output = Path(tmp)
            config, row = self.fixture(output)
            self.assertEqual(len(summary.reconcile(output, config)), 1)
            row["successful_p99_ms"] = 9.0
            self.write_row(output, row)
            with self.assertRaisesRegex(ValueError, "successful_p99_ms"):
                summary.reconcile(output, config)

    def test_checkout_requires_persisted_correctness_evidence(self):
        with TemporaryDirectory() as tmp:
            output = Path(tmp)
            config, _ = self.fixture(output, checkout=True)
            self.assertEqual(len(summary.reconcile(output, config)), 1)
            (output / "checkout-2-correctness.json").unlink()
            with self.assertRaises(FileNotFoundError):
                summary.reconcile(output, config)

    def test_checkout_rejects_persisted_order_count_drift(self):
        with TemporaryDirectory() as tmp:
            output = Path(tmp)
            config, _ = self.fixture(output, checkout=True)
            path = output / "checkout-2-correctness.json"
            report = json.loads(path.read_text())
            report["created"] = 1
            path.write_text(json.dumps(report))
            with self.assertRaisesRegex(ValueError, "correctness"):
                summary.reconcile(output, config)

    def test_checkout_rejects_duplicate_receipts(self):
        with TemporaryDirectory() as tmp:
            output = Path(tmp)
            config, _ = self.fixture(output, checkout=True)
            path = output / "checkout-2.json"
            data = json.loads(path.read_text())
            data["receipts"][1]["order"] = data["receipts"][0]["order"]
            path.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "receipts"):
                summary.reconcile(output, config)

    def test_spread_keeps_zero_and_missing_success_separate(self):
        self.assertEqual(summary.stats([0, 10, 20]), dict(samples=3, median=10, min=0, max=20))
        self.assertEqual(summary.stats([]), dict(samples=0, median=None, min=None, max=None))

    def test_missing_execution_cannot_be_reported_as_verified(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            protocol = root / "protocol.json"
            protocol.write_text(json.dumps(dict(id="missing", common={}, groups=dict(final=[]))))
            result, rows = summary.summarize(root, protocol)
            self.assertFalse(result["ready"])
            self.assertFalse(result["single_environment_verified"])
            summary.write_report(root, result, rows)
            self.assertIn("missing suite report", (root / "RESULTS.md").read_text())

    def test_export_preserves_checkout_columns_alongside_read_rows(self):
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "measurements.csv"
            summary.write_csv(path, [dict(api="foods", successful_requests=2),
                                     dict(api="checkout", successful_requests=1, data_errors=0)])
            rows = summary.baseline.read_csv(path)
            self.assertEqual(rows[0]["data_errors"], "")
            self.assertEqual(rows[1]["data_errors"], "0")

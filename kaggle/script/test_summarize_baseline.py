import csv
from dataclasses import asdict
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from runner import Config

spec = importlib.util.spec_from_file_location("baseline_summary", Path(__file__).with_name("summarize-baseline.py"))
summary = importlib.util.module_from_spec(spec)
spec.loader.exec_module(summary)


class BaselineSummaryTests(unittest.TestCase):
    def fixture(self, root):
        config = json.loads(json.dumps(asdict(Config(apis=["foods"], levels=[1], duration="1s", warmup="1s"))))
        artifacts = {label: dict(revision=revision * 40, sha256={"application.jar": revision})
                     for label, revision in (("before", "a"), ("after", "b"))}
        protocol = root / "protocol.json"
        protocol.write_text(json.dumps(dict(id="test", common=config, artifacts=artifacts,
                                            groups=dict(main=[dict(name="food", config={})]))))
        folder = root / "main"
        inputs = folder / "inputs"
        inputs.mkdir(parents=True)
        (inputs / "protocol.json").write_bytes(protocol.read_bytes())
        (inputs / "sha256.json").write_text("{}")
        records = []
        for label in artifacts:
            outputs = []
            for repetition in range(3):
                relative = f"raw/food/{label}/{repetition}"
                outputs.append(relative)
                output = folder / relative
                output.mkdir(parents=True)
                (output / "status.txt").write_text("completed")
                (output / "load_test_report.png").touch()
                (output / "manifest.json").write_text(json.dumps(dict(version=1, **artifacts[label], config=config,
                    environment=dict(cpu="same"), fixture=dict(logical_sha256="same"))))
                row = dict(api="foods", executor="constant-vus", vus=1, target_rps="", passed=False,
                           requests=10, successful_requests=9, error_requests=1, rejected_requests=0,
                           dropped_iterations=0, rps=10, successful_rps=9, p95_ms=10, p99_ms=11,
                           successful_p95_ms=9, status_counts='{"200":9,"500":1}',
                           error_code_counts='{"HTTP_500":1}')
                with (output / "summary.csv").open("w") as stream:
                    writer = csv.DictWriter(stream, fieldnames=row)
                    writer.writeheader()
                    writer.writerow(row)
                (output / "server.csv").write_text("mysql_cpu_pct,mysql_rss_bytes,errors,missed_intervals,interval_s\n10,1024,,0,5\n")
            records.append(dict(case="food", revision=label, measurement_completed=True,
                                plots_completed=True, outputs=outputs))
        (folder / "suite-report.json").write_text(json.dumps(dict(protocol="test", group="main", records=records)))
        return protocol

    def test_valid_measurements_keep_threshold_failures(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            result = summary.summarize(root, self.fixture(root))
            self.assertTrue(result["ready"], result)
            self.assertEqual(result["measurement_rows"], 6)
            self.assertEqual(result["phase2_threshold_failures"], 3)
            rows = summary.read_csv(root / "comparison.csv")
            self.assertEqual(rows[0]["before_runs"], "3")
            self.assertEqual(rows[0]["after_successful_rps_median"], "9.0")
            self.assertEqual(rows[0]["after_error_requests"], "3")

    def test_environment_drift_invalidates_comparison(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            protocol = self.fixture(root)
            path = root / "main/raw/food/after/1/manifest.json"
            report = json.loads(path.read_text())
            report["environment"]["cpu"] = "different"
            path.write_text(json.dumps(report))
            result = summary.summarize(root, protocol)
            self.assertFalse(result["ready"])
            self.assertTrue(any("environment.cpu" in issue for issue in result["invalid_evidence"]))

    def test_frozen_configs_before_collector_switch_remain_valid(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            protocol = self.fixture(root)
            data = json.loads(protocol.read_text())
            data["common"].pop("collect_checkout_queue")
            protocol.write_text(json.dumps(data))
            (root / "main/inputs/protocol.json").write_bytes(protocol.read_bytes())
            for path in root.glob("main/raw/**/manifest.json"):
                manifest = json.loads(path.read_text())
                manifest["config"].pop("collect_checkout_queue")
                path.write_text(json.dumps(manifest))
            result = summary.summarize(root, protocol)
            self.assertTrue(result["ready"], result)

    def test_explicit_collector_setting_must_not_be_missing(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            protocol = self.fixture(root)
            for path in root.glob("main/raw/**/manifest.json"):
                manifest = json.loads(path.read_text())
                manifest["config"].pop("collect_checkout_queue")
                path.write_text(json.dumps(manifest))
            result = summary.summarize(root, protocol)
            self.assertFalse(result["ready"])
            self.assertTrue(any("configuration drift" in issue for issue in result["invalid_evidence"]))

    def test_missing_repetition_is_not_silently_aggregated(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            protocol = self.fixture(root)
            path = root / "main/suite-report.json"
            report = json.loads(path.read_text())
            report["records"][1]["outputs"].pop()
            path.write_text(json.dumps(report))
            result = summary.summarize(root, protocol)
            self.assertFalse(result["ready"])
            self.assertTrue(any("repetition count" in issue for issue in result["invalid_evidence"]))

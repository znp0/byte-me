import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

spec = importlib.util.spec_from_file_location("baseline_suite", Path(__file__).with_name("run-baseline-suite.py"))
suite = importlib.util.module_from_spec(spec)
spec.loader.exec_module(suite)


class BaselineSuiteTests(unittest.TestCase):
    @patch.object(suite, "load_runner")
    @patch.object(suite.subprocess, "run")
    def test_artifact_drift_is_rejected_before_measurement(self, execute, load):
        load.return_value.manifest.inputs.return_value = ("changed", {"application.jar": "changed"})
        with self.assertRaisesRegex(ValueError, "frozen protocol"):
            suite.verify(Path("dataset"), dict(revision="expected", sha256={}))

    def run_fixture(self, root, fail_first=False):
        protocol = root / "protocol.json"
        protocol.write_text(json.dumps(dict(id="test", common=dict(runs=3), artifacts=dict(before={}, after={}),
                                           groups=dict(test=[dict(name="one", config={}), dict(name="two", config={})]))))
        notebook = root / "notebook.ipynb"
        notebook.write_text('{"cells": []}')
        calls = []

        def run(output, config):
            calls.append(output.parts[-2:])
            if fail_first and len(calls) == 1:
                raise ValueError("fixture rejected")
            output.mkdir(parents=True)
            (output / "summary.csv").write_text("passed\nFalse\n")
            return [output]

        runner = SimpleNamespace(Config=lambda **kwargs: kwargs, run=run)
        with patch.object(suite, "verify"), patch.object(suite, "load_runner", return_value=runner), \
                patch.object(suite, "render"):
            if fail_first:
                with self.assertRaisesRegex(RuntimeError, "Some suite cases failed"):
                    suite.run_suite(protocol, "test", root, root, notebook, root / "result")
            else:
                suite.run_suite(protocol, "test", root, root, notebook, root / "result")
        self.assertEqual(calls, [("one", "before"), ("one", "after"), ("two", "after"), ("two", "before")])
        with zipfile.ZipFile(root / "result.zip") as archive:
            report = json.loads(archive.read("suite-report.json"))
            self.assertIn("inputs/protocol.json", archive.namelist())
        return report

    def test_threshold_failures_are_kept_and_both_revisions_are_measured(self):
        with TemporaryDirectory() as tmp:
            report = self.run_fixture(Path(tmp))
            self.assertTrue(all(r["measurement_completed"] and r["plots_completed"] for r in report["records"]))

    def test_setup_failure_keeps_evidence_and_continues_other_comparisons(self):
        with TemporaryDirectory() as tmp:
            report = self.run_fixture(Path(tmp), fail_first=True)
            self.assertIn("fixture rejected", report["records"][0]["error"])
            self.assertTrue(report["records"][-1]["measurement_completed"])

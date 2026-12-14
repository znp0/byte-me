import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import benchmark
import runner


class RunnerTests(unittest.TestCase):
    def test_config_accepts_json_and_validates_before_start(self):
        config = runner.Config(apis=["cart"], levels=[2], duration="2s", warmup="0s", runs=1)
        self.assertEqual(config.apis, ("cart",))
        self.assertEqual(config.levels, (2,))
        for invalid in (dict(apis=["nope"]), dict(levels=[]), dict(levels=[1, 1]), dict(runs=0),
                        dict(sample_interval_s=0), dict(sample_timeout_s=0), dict(sample_timeout_s=6),
                        dict(duration="0s"), dict(warmup="-1s"), dict(tomcat_max_threads=-1),
                        dict(hikari_maximum_pool_size=0), dict(app_url="http://example.com:80"),
                        dict(metrics_url="http://127.0.0.1:99999"), dict(jvm=["-Dpassword=secret"])):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                runner.Config(**invalid)

    def test_same_config_has_distinct_runs(self):
        with TemporaryDirectory() as tmp:
            a = runner.new_output(tmp, "revision", runner.Config())
            b = runner.new_output(tmp, "revision", runner.Config())
            c = runner.new_output(tmp, "revision", runner.Config(warmup="2s"))
            self.assertEqual(a.parent, b.parent)
            self.assertNotEqual(a, b)
            self.assertNotEqual(a.parent, c.parent)

    def test_child_is_reaped_on_interrupt(self):
        with self.assertRaises(KeyboardInterrupt):
            with benchmark.managed_process([sys.executable, "-c", "import time;time.sleep(60)"]) as proc:
                raise KeyboardInterrupt
        self.assertIsNotNone(proc.poll())

    @patch("benchmark.subprocess.Popen")
    def test_hung_child_is_killed(self, popen):
        proc = popen.return_value
        proc.poll.return_value = None
        proc.wait.side_effect = [subprocess.TimeoutExpired("java", 15), -9]
        with benchmark.managed_process(["java"]):
            pass
        proc.kill.assert_called_once()
        self.assertEqual(proc.wait.call_count, 2)

    @patch("runner.subprocess.run")
    @patch("runner.manifest.inputs", return_value=("a" * 40, {}))
    @patch("runner.manifest.environment", return_value={})
    @patch("runner.run_once")
    def test_failed_repetition_keeps_previous_result(self, execute, *_):
        execute.side_effect = [{"logical_sha256": "test"}, RuntimeError("setup failed")]
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ("SHA256SUMS", "revision.txt"):
                (root / name).touch()
            config = runner.Config(runs=3)
            with patch.object(runner, "__file__", str(root / "runner.py")), self.assertRaises(RuntimeError):
                runner.run(root / "output", config)
            paths = [call.args[1] for call in execute.call_args_list]
            self.assertEqual(len(paths), 2)
            self.assertEqual([p.joinpath("status.txt").read_text().strip() for p in paths],
                             ["completed", "failed"])
            self.assertIn("setup failed", (paths[1] / "runner.log").read_text())
            self.assertEqual(runner.Config(**json.loads((paths[0] / "config.json").read_text())), config)

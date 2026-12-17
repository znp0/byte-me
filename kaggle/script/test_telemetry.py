from concurrent.futures import ThreadPoolExecutor
import subprocess
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

import requests

from runner import Config
import telemetry


class TelemetryTests(unittest.TestCase):
    def mysql_process(self, root, pid, name="mysqld", state="S"):
        folder = root / str(pid)
        folder.mkdir()
        (folder / "comm").write_text(name)
        (folder / "stat").write_text(f"{pid} ({name}) {state} 0")

    @patch.dict(os.environ, {}, clear=True)
    def test_missing_pid_file_finds_only_live_mysql_process(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.mysql_process(root, 7)
            self.mysql_process(root, 8, "java")
            self.mysql_process(root, 9, state="Z")
            with patch("telemetry.subprocess.check_output", return_value=f"{root}/missing.pid\t{root}"):
                self.assertEqual(telemetry.mysql_pid(1, proc_root=root), 7)

    @patch.dict(os.environ, {}, clear=True)
    def test_pid_file_is_preferred_and_ambiguous_fallback_is_rejected(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.mysql_process(root, 7)
            self.mysql_process(root, 8)
            pid_file = root / "server.pid"
            pid_file.write_text("8")
            with patch("telemetry.subprocess.check_output", return_value=f"{pid_file}\t{root}"):
                self.assertEqual(telemetry.mysql_pid(1, proc_root=root), 8)
                pid_file.write_text("99")
                with self.assertRaisesRegex(ValueError, "Cannot identify one MySQL"):
                    telemetry.mysql_pid(1, proc_root=root)

    @patch.dict(os.environ, {}, clear=True)
    def test_relative_pid_file_is_resolved_against_mysql_datadir(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.mysql_process(root, 7)
            self.mysql_process(root, 8)
            datadir = root / "data"
            datadir.mkdir()
            (datadir / "server.pid").write_text("8")
            with patch("telemetry.subprocess.check_output", return_value=f"server.pid\t{datadir}\n"):
                # Two servers make a /proc fallback ambiguous; the relative file
                # must identify the server associated with this MySQL connection.
                self.assertEqual(telemetry.mysql_pid(1, port=3307, proc_root=root), 8)

    def test_explicit_pid_is_validated_without_falling_back(self):
        with TemporaryDirectory() as tmp, patch("telemetry.subprocess.check_output") as query:
            root = Path(tmp)
            self.mysql_process(root, 7)
            self.mysql_process(root, 8, "java")
            for value, valid in (("7", True), ("8", False), ("0", False), ("oops", False)):
                with self.subTest(value=value), patch.dict(os.environ, BENCHMARK_MYSQL_PID=value):
                    if valid:
                        self.assertEqual(telemetry.mysql_pid(1, proc_root=root), 7)
                    else:
                        with self.assertRaises(ValueError):
                            telemetry.mysql_pid(1, proc_root=root)
            query.assert_not_called()

    def test_proc_stat_and_per_core_cpu(self):
        fields = ["S"] + ["0"] * 21
        fields[11], fields[12], fields[19], fields[21] = "8", "2", "123", "42"
        with patch("pathlib.Path.read_text", return_value="7 (java ) process) " + " ".join(fields)):
            self.assertEqual(telemetry.process_stats(7), (123, 10, 42 * telemetry.PAGE_SIZE))
        previous = {"jvm": (123, 10, 42)}
        row = {}
        with patch("telemetry.process_stats", return_value=(123, 10 + 3 * telemetry.TICKS, 84)):
            telemetry.sample_processes(row, {"jvm": 7}, previous, 2, [])
        self.assertEqual(row["jvm_cpu_pct"], 150)
        self.assertEqual(row["jvm_rss_bytes"], 84)

    def test_missing_pid_or_failed_read_leaves_blanks(self):
        row, errors = {}, []
        with patch("telemetry.process_stats", side_effect=ProcessLookupError):
            telemetry.sample_processes(row, {"mysql": None, "k6": 7}, {}, 1, errors)
        self.assertEqual(errors, ["mysql:pid_unavailable", "k6:ProcessLookupError"])
        self.assertNotIn("k6_cpu_pct", row)
        self.assertNotIn("mysql_rss_bytes", row)

    def test_reused_pid_does_not_report_another_process(self):
        previous, row, errors = {"mysql": (123, 10, 84)}, {}, []
        with patch("telemetry.process_stats", side_effect=[FileNotFoundError, (456, 20, 42)]):
            for _ in range(2):
                telemetry.sample_processes(row, {"mysql": 7}, previous, 1, errors)
        self.assertIn("mysql:pid_changed", errors)
        self.assertNotIn("mysql_rss_bytes", row)
        self.assertNotIn("mysql_cpu_pct", row)

    def test_actuator_errors_do_not_hide_sql(self):
        def get(url, **kwargs):
            self.assertEqual(kwargs["timeout"], 0.5)
            if url.endswith(".pending"):
                raise requests.ReadTimeout("sensitive detail")
            response = requests.Response()
            response.status_code = 503
            return response

        errors = []
        with patch("requests.get", get), patch("telemetry.sql_counters", return_value=(3, 1)), \
                ThreadPoolExecutor(3) as pool:
            data = telemetry.collect(pool, Config(sample_timeout_s=0.5), "db", {}, [], errors)
        self.assertEqual(errors, ["hikari:ReadTimeout", "http:HTTP_503"])
        self.assertIsNone(data["hikari"])
        self.assertIsNone(data["http"])
        self.assertEqual(data["sql"][1], (3, 1))

    def test_real_zero_pending_and_missing_sql_are_distinct(self):
        response = Mock()
        response.json.return_value = {"measurements": [{"statistic": "VALUE", "value": 0}]}
        errors = []
        with patch("requests.get", return_value=response), \
                patch("subprocess.check_output", return_value="NULL NULL"), ThreadPoolExecutor(3) as pool:
            data = telemetry.collect(pool, Config(), "db", {}, [], errors)
        self.assertEqual(data["hikari"][1], 0)
        self.assertIsNone(data["sql"])
        self.assertCountEqual(errors, ["http:KeyError", "sql:ValueError"])

    def test_counter_gaps_and_no_events(self):
        row, errors = {}, []
        telemetry.counter_delta(row, "http", None, (3, (10, 5)), errors)
        self.assertNotIn("server_rps", row)
        self.assertEqual(errors, ["http:no_baseline"])
        telemetry.counter_delta(row, "http", (3, (10, 5)), (7, (10, 5)), errors)
        self.assertEqual(row["server_rps"], 0)
        self.assertIsNone(row["server_avg_ms"])
        telemetry.counter_delta(row, "sql", (3, (10, 5)), (7, (1, 1)), errors)
        self.assertNotIn("sql_count", row)
        self.assertIn("sql:counter_reset", errors)

    def test_delayed_sample_skips_deadline_and_records_actual_interval(self):
        process, writer = Mock(pid=12), Mock()
        process.wait.side_effect = [subprocess.TimeoutExpired("k6", 5), 0]
        data = dict(hikari=(0, 0), http=None, sql=None)
        with patch("telemetry.time.monotonic", side_effect=[0, 0, 12, 12.1, 12.1, 13, 13.1]), \
                patch("telemetry.collect", return_value=data), \
                patch("telemetry.process_stats", return_value=(1, 5, 1024)):
            telemetry.monitor(process, writer, "login", 35, Config(), "db", {}, [], {}, None, ([], data))
        start, sample, end = [call.args[0] for call in writer.writerow.call_args_list]
        self.assertNotIn("k6_cpu_pct", start)
        self.assertEqual(sample["interval_s"], 12)
        self.assertEqual(sample["late_s"], 7)
        self.assertEqual(sample["missed_intervals"], 1)
        self.assertAlmostEqual(process.wait.call_args.kwargs["timeout"], 2.9)
        self.assertEqual(end["phase"], "end")
        self.assertNotIn("k6_pid", end)

    def test_checkout_admission_metrics_collected_only_for_checkout_runs(self):
        def fake_get(url, **kwargs):
            resp = Mock(status_code=200)
            if url.endswith("hikaricp.connections.pending"):
                resp.json.return_value = {"measurements": [{"statistic": "VALUE", "value": 1}]}
            elif url.endswith("checkout.admission.waiting"):
                resp.json.return_value = {"measurements": [{"statistic": "VALUE", "value": 4}]}
            elif url.endswith("checkout.admission.wait"):
                resp.json.return_value = {"measurements": [
                    {"statistic": "COUNT", "value": 10},
                    {"statistic": "TOTAL_TIME", "value": 0.5},
                    {"statistic": "MAX", "value": 0.12},
                ]}
            else:
                resp.json.return_value = {"measurements": [
                    {"statistic": "COUNT", "value": 20},
                    {"statistic": "TOTAL_TIME", "value": 1.0},
                ]}
            return resp

        errors = []
        cfg = Config(mixed_load={"checkout": 50, "foods": 100, "cart": 50}, collect_checkout_queue=True)
        with patch("requests.get", side_effect=fake_get), \
                patch("telemetry.sql_counters", return_value=(10, 20.0)), \
                ThreadPoolExecutor(3) as pool:
            data = telemetry.collect(pool, cfg, "db", {}, None, errors)
        self.assertEqual(errors, [])
        self.assertEqual(data["checkout_waiting"][1], 4)
        self.assertEqual(data["checkout_wait"][1], (10, 500.0))
        with patch("requests.get", side_effect=fake_get) as get, \
                patch("telemetry.sql_counters", return_value=(10, 20.0)), ThreadPoolExecutor(3) as pool:
            telemetry.collect(pool, Config(), "db", {}, None, [])
        self.assertFalse(any("checkout.admission" in c.args[0] for c in get.call_args_list))
        with patch("requests.get", side_effect=fake_get) as get, \
                patch("telemetry.sql_counters", return_value=(10, 20.0)), ThreadPoolExecutor(3) as pool:
            telemetry.collect(pool, Config(apis=["checkout"], collect_checkout_queue=False), "db", {}, None, [])
        self.assertFalse(any("checkout.admission" in c.args[0] for c in get.call_args_list))

    def test_checkout_wait_uses_interval_without_warmup_or_missing_baseline(self):
        row, errors = {}, []
        telemetry.checkout_wait_delta(row, (1, (100, 8000)), (2, (102, 8060)), errors)
        self.assertEqual(row, {"checkout_queue_wait_count": 2, "checkout_queue_wait_avg_ms": 30})
        self.assertEqual(errors, [])
        for previous, current, expected in [
            (None, (2, (102, 8060)), ["checkout_wait:no_baseline"]),
            ((1, None), (2, (102, 8060)), ["checkout_wait:no_baseline"]),
            ((1, (100, 8000)), (2, (2, 60)), ["checkout_wait:counter_reset"]),
            ((1, None), (2, None), []),
            ((1, (100, 8000)), None, []),
        ]:
            with self.subTest(previous=previous, current=current):
                row, errors = {}, []
                telemetry.checkout_wait_delta(row, previous, current, errors)
                self.assertEqual(row, {})
                self.assertEqual(errors, expected)

    def test_checkout_metrics_absent_on_phase1_are_optional(self):
        response = Mock(status_code=404)
        with patch("requests.get", return_value=response):
            for name in ("checkout.admission.wait", "checkout.admission.waiting"):
                self.assertEqual(telemetry.timed(telemetry.optional_metric, "http://127.0.0.1:9090", {}, 1, name)[1], None)
        response.raise_for_status.assert_not_called()

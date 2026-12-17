import csv
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import call, patch

import benchmark
import runner


class RunnerTests(unittest.TestCase):
    def test_config_accepts_json_and_validates_before_start(self):
        config = runner.Config(apis=["cart"], levels=[2], duration="2s", warmup="0s", runs=1)
        self.assertEqual(config.apis, ("cart",))
        self.assertEqual(config.levels, (2,))
        for invalid in (dict(apis=["nope"]), dict(levels=[]), dict(levels=[1, 1]), dict(runs=0),
                        dict(executor="unknown"), dict(arrival_vus=0), dict(cart_mode="other"),
                        dict(mixed_load={"foods": 1}), dict(mixed_load={"cart": True, "foods": 1}),
                        dict(mixed_load={"login": 1, "cart_write": 1}),
                        dict(cooldown_s=0), dict(cooldown_s=True), dict(sample_interval_s=0), dict(sample_timeout_s=0), dict(sample_timeout_s=6),
                        dict(duration="0s"), dict(warmup="-1s"), dict(tomcat_max_threads=-1),
                        dict(hikari_maximum_pool_size=0), dict(app_url="http://example.com:80"),
                        dict(metrics_url="http://127.0.0.1:99999"), dict(jvm=["-Dpassword=secret"])):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                runner.Config(**invalid)

    def test_cart_matrix_keeps_same_fixtures_for_both_modes(self):
        cases = runner.cart_matrix(runner.Config(levels=[2, 5]))
        self.assertEqual({(c.cart_size, c.cart_mode) for c in cases},
                         {(n, mode) for n in (1, 10, 50) for mode in ("independent", "shared")})
        self.assertTrue(all(c.account_count == 5 and c.apis == ("cart_write",) for c in cases))

    def test_mixed_uses_one_workload_and_disjoint_vus(self):
        loads = {"login": 2, "foods": 3, "cart": 4}
        self.assertEqual(runner.Config(mixed_load=loads).account_count, 9)
        config = runner.Config(mixed_load=loads, executor="constant-arrival-rate", arrival_vus=2)
        self.assertEqual(config.account_count, 6)
        self.assertEqual(config.workloads, [loads])

    def test_app_env_validates_allowed_tuning_keys(self):
        cfg = runner.Config(app_env={
            "ORDER_CHECKOUT_MAX_CONCURRENT": "8",
            "DB_POOL_CONNECTION_TIMEOUT_MS": "2000",
            "DB_JDBC_SOCKET_TIMEOUT_MS": "5000",
            "DB_QUERY_TIMEOUT_MS": "4000",
            "AUTH_BCRYPT_BULKHEAD_ENABLED": "false",
        })
        self.assertEqual(cfg.app_env["ORDER_CHECKOUT_MAX_CONCURRENT"], "8")
        self.assertEqual(cfg.app_env["AUTH_BCRYPT_BULKHEAD_ENABLED"], "false")
        self.assertFalse(runner.Config(collect_checkout_queue=False).collect_checkout_queue)
        with self.assertRaises(ValueError):
            runner.Config(collect_checkout_queue="false")
        for bad in ({"DB_PASSWORD": "secret"}, {"ORDER_CHECKOUT_MAX_CONCURRENT": 8},
                    {"ORDER_CHECKOUT_UNKNOWN": "8"}, {"DB_JDBC_UNKNOWN": "5"},
                    {"ORDER_CHECKOUT_MAX_CONCURRENT": "8", 1: "unexpected"}):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                runner.Config(app_env=bad)

    def test_checkout_example_loads_directly_and_keeps_same_fixture_when_disabled(self):
        path = Path(__file__).with_name("configs") / "checkout-admission.json"
        raw = json.loads(path.read_text())
        enabled = runner.Config(**raw)
        raw["app_env"]["ORDER_CHECKOUT_ADMISSION_ENABLED"] = "false"
        disabled = runner.Config(**raw)
        self.assertEqual(enabled.workloads, disabled.workloads)
        self.assertEqual(enabled.account_count, 400)
        self.assertEqual(enabled.account_count, disabled.account_count)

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

    @patch("benchmark.time.sleep")
    @patch("benchmark.telemetry.mysql_pid", return_value=1)
    @patch("benchmark.Fixture")
    @patch("benchmark.run_case", return_value=[{"passed": True}])
    def test_cooldown_only_between_cases(self, run_case, fixture, mysql_pid, sleep):
        config = runner.Config(apis=["foods", "cart"], levels=[1, 3], cooldown_s=7)
        fixture.return_value.accounts = [{"token": "test"}]
        with TemporaryDirectory() as tmp, patch("builtins.print"):
            benchmark.run(tmp, config, "test_db", None, None, 2)
        self.assertEqual(run_case.call_count, 4)
        self.assertEqual(sleep.call_args_list, [call(7)] * 3)

    @patch("benchmark.telemetry.mysql_pid", return_value=1)
    @patch("benchmark.Fixture")
    @patch("benchmark.run_case", return_value=[{"passed": True}])
    def test_switching_orders_to_mixed_does_not_require_employee_token(self, run_case, fixture, mysql_pid):
        config = runner.Config(apis=["orders"], mixed_load={"foods": 1, "cart": 1})
        fixture.return_value.accounts = [{"token": "test"}]
        del fixture.return_value.employee_token
        with TemporaryDirectory() as tmp, patch("builtins.print"):
            benchmark.run(tmp, config, "test_db", None, None, 2)
        run_case.assert_called_once()
        self.assertEqual(run_case.call_args.args[1], {"cart": 1, "foods": 1})

    @patch("runner.time.sleep")
    @patch("runner.subprocess.run")
    @patch("runner.manifest.inputs", return_value=("a" * 40, {}))
    @patch("runner.manifest.environment", return_value={})
    @patch("runner.run_once")
    def test_failed_repetition_keeps_previous_result(self, execute, environment, inputs, run, sleep):
        execute.side_effect = [{"logical_sha256": "test"}, RuntimeError("setup failed")]
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ("SHA256SUMS", "revision.txt"):
                (root / name).touch()
            config = runner.Config(runs=3)
            with patch.object(runner, "__file__", str(root / "runner.py")), self.assertRaises(RuntimeError):
                runner.run(root / "output", config)
            paths = [call.args[1] for call in execute.call_args_list]
            sleep.assert_called_once_with(config.cooldown_s)
            self.assertEqual(len(paths), 2)
            self.assertEqual([p.joinpath("status.txt").read_text().strip() for p in paths],
                             ["completed", "failed"])
            self.assertIn("setup failed", (paths[1] / "runner.log").read_text())
            self.assertEqual(runner.Config(**json.loads((paths[0] / "config.json").read_text())), config)


class AggregateTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.config = runner.Config(apis=["cart"], levels=[1, 3])
        self.outputs = []
        for index, value in enumerate([50, 10, 90]):
            output = runner.new_output(tmp.name, "revision", self.config)
            self.outputs.append(output)
            report = dict(version=1, revision="revision", run_id=output.name, environment={},
                          config=runner.asdict(self.config), sha256={}, fixture={"hash": "same"})
            (output / "manifest.json").write_text(json.dumps(report))
            (output / "status.txt").write_text("completed\n")
            (output / "summary.csv").write_text(
                "api,vus,duration,passed,p95_ms,successful_p95_ms\n"
                f"cart,1,60s,{index != 0},{value},{value if index else ''}\n"
                f"cart,3,60s,False,{value + 100},\n")
            (output / "cart-1-warmup.log").write_text("warm-up only")

    def test_aggregate_separates_levels_and_preserves_missing_latency(self):
        folder = runner.aggregate(self.outputs, self.config)
        with (folder / "runs.csv").open() as stream:
            rows = list(csv.DictReader(stream))
        self.assertEqual(len(rows), 6)
        self.assertEqual([r["run_id"] for r in rows[::2]], [p.name for p in self.outputs])
        with (folder / "aggregate.csv").open() as stream:
            stats = {(r["vus"], r["metric"]): r for r in csv.DictReader(stream)}
        one = stats["1", "p95_ms"]
        self.assertEqual([one[k] for k in ("runs", "passed_runs", "median", "min", "max")],
                         ["3", "2", "50.0", "10.0", "90.0"])
        self.assertEqual(stats["3", "p95_ms"]["median"], "150.0")
        self.assertEqual(stats["1", "successful_p95_ms"]["samples"], "2")
        empty = stats["3", "successful_p95_ms"]
        self.assertEqual([empty[k] for k in ("samples", "median", "min", "max")], ["0", "", "", ""])

    def test_arrival_groups_by_rate_even_when_vu_pools_match(self):
        config = runner.Config(apis=["cart"], levels=[1, 3], executor="constant-arrival-rate")
        for output in self.outputs:
            path = output / "manifest.json"
            path.write_text(json.dumps(dict(json.loads(path.read_text()), config=runner.asdict(config))))
            (output / "summary.csv").write_text(
                "api,vus,target_rps,executor,duration,passed,dropped_iterations,load_met\n"
                "cart,50,1,constant-arrival-rate,60s,True,0,1\n"
                "cart,50,3,constant-arrival-rate,60s,False,5,0\n")
        folder = runner.aggregate(self.outputs, config)
        with (folder / "aggregate.csv").open() as stream:
            rows = [r for r in csv.DictReader(stream) if r["metric"] == "dropped_iterations"]
        self.assertEqual([(r["target_rps"], r["median"]) for r in rows], [("1", "0.0"), ("3", "5.0")])

    def test_smoke_does_not_publish_statistics(self):
        self.assertIsNone(runner.aggregate(self.outputs[:1], runner.Config(runs=1)))
        self.assertIsNone(runner.aggregate(self.outputs, runner.Config(warmup="0s")))

    def test_reject_incomplete_duplicate_or_incompatible_runs(self):
        with self.assertRaisesRegex(ValueError, "distinct"):
            runner.aggregate(self.outputs[:1] * 3, self.config)
        last = self.outputs[-1]
        status = last / "status.txt"
        status.write_text("failed")
        with self.assertRaisesRegex(ValueError, "Incomplete run"):
            runner.aggregate(self.outputs, self.config)
        status.write_text("completed")
        path = last / "summary.csv"
        path.write_text(path.read_text().split("cart,3")[0])
        with self.assertRaisesRegex(ValueError, "Missing measurements"):
            runner.aggregate(self.outputs, self.config)
        path = last / "manifest.json"
        report = json.loads(path.read_text())
        report["fixture"] = {"hash": "different"}
        path.write_text(json.dumps(report))
        with self.assertRaisesRegex(ValueError, "fixture"):
            runner.aggregate(self.outputs, self.config)
        self.assertFalse(list(last.parent.glob("aggregate-*")))

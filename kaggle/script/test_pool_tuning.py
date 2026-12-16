from dataclasses import asdict, replace
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import pool_tuning as tuning
import runner


def result(latency=100):
    return dict(apis={api: dict(successful_rps=100, successful_p95_ms=latency,
                                successful_p99_ms=latency * 2, error_requests=0,
                                rejected_requests=0, dropped_iterations=0, load_met=3)
                      for api in ("login", "foods", "cart")},
                resources=dict(cpu_cost=1, hikari_pending=0))


class PoolTests(unittest.TestCase):
    def setUp(self):
        protocol = Path(__file__).parent / "configs/baseline-20261215.json"
        self.base = tuning.workload(runner, json.loads(protocol.read_text()))
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.output = Path(tmp.name) / "experiment"

    def test_keep_control_if_improvement_is_small(self):
        self.assertEqual(tuning.select({50: result(), 4: result(98)}, 50)["selected"], 50)

    def test_regression_on_one_api_or_resource_blocks_gain(self):
        for field, value in (("successful_rps", 94), ("successful_p95_ms", 111),
                             ("successful_p99_ms", 221), ("error_requests", 1),
                             ("rejected_requests", 1), ("dropped_iterations", 1),
                             ("load_met", 2), ("cpu_cost", 1.11), ("hikari_pending", 2)):
            with self.subTest(field=field):
                candidate = result(50)
                target = candidate["resources"] if field in candidate["resources"] else candidate["apis"]["cart"]
                target[field] = value
                self.assertEqual(tuning.select({50: result(), 8: candidate}, 50)["selected"], 50)

    def test_no_selection_for_smoke(self):
        for config in (replace(self.base, runs=1), replace(self.base, warmup="0s")):
            with self.assertRaisesRegex(ValueError, "warm-up"):
                tuning.experiment(self.output, runner, config)

    def summary_rows(self, config, failed=()):
        rows = [dict(api=api, target_rps=rate, duration=config.duration,
                     successful_requests=100, **result()["apis"][api])
                for api, rate in config.mixed_load.items()]
        for row in rows:
            if row["api"] in failed:
                row.update(successful_requests=0, successful_rps=0, successful_p95_ms="",
                           successful_p99_ms="", rejected_requests=100, load_met=0)
        return rows

    def samples(self):
        return [dict(phase="sample", missed_intervals="0", late_s=".02", errors="",
                     jvm_cpu_pct="220", mysql_cpu_pct="80", k6_cpu_pct="15",
                     hikari_pending="2") for _ in range(12)]

    def test_zero_successes_are_preserved_with_null_latency_and_cpu_cost(self):
        for failed in (("login",), tuple(self.base.mixed_load)):
            with self.subTest(failed=failed), patch.object(tuning, "rows", side_effect=[
                    self.summary_rows(self.base, failed), self.samples()]):
                apis, resources = tuning.measure(self.output, self.base)
            for api in failed:
                self.assertIsNone(apis[api]["successful_p95_ms"])
                self.assertEqual(apis[api]["rejected_requests"], 100)
            if len(failed) == 3:
                self.assertIsNone(resources["cpu_cost"])
            else:
                self.assertEqual(resources["cpu_cost"], 1.5)
            tuning.save(self.output.with_suffix(".json"), dict(apis=apis, resources=resources))

    def test_zero_success_does_not_hide_inconsistent_measurements(self):
        for field, value in (("successful_rps", 1), ("successful_p95_ms", 12)):
            rows = self.summary_rows(self.base, ("login",))
            next(row for row in rows if row["api"] == "login")[field] = value
            with patch.object(tuning, "rows", return_value=rows), \
                    self.assertRaisesRegex(ValueError, "Inconsistent zero-success"):
                tuning.measure(self.output, self.base)

    def test_stale_or_abbreviated_revision_is_rejected(self):
        with patch.object(runner.manifest, "inputs", return_value=("a" * 40, {})):
            self.assertEqual(tuning.verify_revision(runner, self.output, "a" * 40), "a" * 40)
            with self.assertRaisesRegex(ValueError, "Stale dataset"):
                tuning.verify_revision(runner, self.output, "b" * 40)
            with self.assertRaisesRegex(ValueError, "full Git commit"):
                tuning.verify_revision(runner, self.output, "aaaaaaa")

    def fake_run(self, root, config):
        paths = []
        for i in range(config.runs):
            p = root / str(i)
            p.mkdir(parents=True)
            tuning.save(p / "manifest.json", dict(config=asdict(config), version=1, revision="abc",
                                                  sha256={}, environment={}, fixture={"rows": 1}))
            paths.append(p)
        return paths

    def test_one_zero_success_repetition_rejects_candidate_and_continues(self):
        original_measure = tuning.measure

        def measured(path, config):
            failed = ("login",) if config.hikari_maximum_pool_size == 4 and path.name == "0" else ()
            with patch.object(tuning, "rows", side_effect=[self.summary_rows(config, failed), self.samples()]):
                return original_measure(path, config)

        with patch.object(runner, "run", side_effect=self.fake_run) as run, \
                patch.object(tuning, "measure", side_effect=measured), patch.object(tuning.time, "sleep"):
            tuning.experiment(self.output, runner, self.base)
        self.assertEqual(run.call_count, 8)
        data = json.loads((self.output / "results.json").read_text())
        login = data["hikari-4-tomcat-200"]["apis"]["login"]
        self.assertEqual(login["successful_rps"], 100)
        self.assertIsNone(login["successful_p95_ms"])
        self.assertEqual(login["rejected_requests"], 100)
        selection = json.loads((self.output / "selection.json").read_text())
        rejected = selection["hikari"]["comparisons"]["4"]
        self.assertIsNone(rejected["score"])
        self.assertIn("login: no successful samples in at least one run", rejected["reasons"])
        self.assertEqual(selection["hikari"]["selected"], 50)
        self.assertTrue((self.output / "selected-config.json").exists())

    def test_unusable_control_collects_all_results_without_recommending_a_config(self):
        original_measure = tuning.measure

        def measured(path, config):
            with patch.object(tuning, "rows", side_effect=[
                    self.summary_rows(config, tuple(config.mixed_load)), self.samples()]):
                return original_measure(path, config)

        with patch.object(runner, "run", side_effect=self.fake_run) as run, \
                patch.object(tuning, "measure", side_effect=measured), patch.object(tuning.time, "sleep"):
            tuning.experiment(self.output, runner, self.base)
        self.assertEqual(run.call_count, 8)
        self.assertEqual(len(json.loads((self.output / "results.json").read_text())), 8)
        selection = json.loads((self.output / "selection.json").read_text())
        self.assertIsNone(selection["hikari"]["selected"])
        self.assertIsNone(selection["tomcat"]["selected"])
        self.assertFalse(selection["all_targets_met"])
        self.assertFalse((self.output / "selected-config.json").exists())

    def test_run_manifest_must_match_the_requested_revision(self):
        with patch.object(runner, "run", side_effect=self.fake_run), \
                self.assertRaisesRegex(ValueError, "Unexpected build revision"):
            tuning.experiment(self.output, runner, self.base, "b" * 40)
        self.assertFalse((self.output / "selection.json").exists())

    def test_two_stages_reuse_control_and_only_change_one_setting(self):
        def summary(paths, config):
            return result(60 if config.tomcat_max_threads == 64 else
                          80 if config.hikari_maximum_pool_size == 12 else 100)
        with patch.object(runner, "run", side_effect=self.fake_run) as run, \
                patch.object(tuning, "summarize", side_effect=summary), \
                patch.object(tuning.time, "sleep"):
            tuning.experiment(self.output, runner, self.base)
        expected = [(p, 200) for p in (50, 4, 8, 12, 16)] + [(12, t) for t in (32, 64, 100)]
        self.assertEqual([call.args[1] for call in run.call_args_list],
                         [replace(self.base, hikari_maximum_pool_size=p, tomcat_max_threads=t)
                          for p, t in expected])
        report = json.loads((self.output / "selection.json").read_text())
        self.assertEqual(report["tomcat"]["selected"], 64)
        self.assertEqual(report["hikari"]["selected"], 12)
        selected = runner.Config(**json.loads((self.output / "selected-config.json").read_text()))
        self.assertEqual(selected, replace(self.base, hikari_maximum_pool_size=12, tomcat_max_threads=64))

    def test_changed_machine_stops_comparison(self):
        def different_machine(root, config):
            paths = self.fake_run(root, config)
            if config.hikari_maximum_pool_size != 50:
                path = paths[0] / "manifest.json"
                tuning.save(path, dict(json.loads(path.read_text()), environment={"cpu": "other"}))
            return paths
        with patch.object(runner, "run", side_effect=different_machine), \
                patch.object(tuning, "summarize", return_value=result()), \
                patch.object(tuning.time, "sleep"), self.assertRaisesRegex(ValueError, "environment"):
            tuning.experiment(self.output, runner, self.base)
        self.assertFalse((self.output / "selection.json").exists())

    def test_partial_telemetry_is_counted_and_missing_pending_is_not_zero(self):
        summary = [dict(api=api, target_rps=rate, duration="60s", successful_requests=100,
                        **result()["apis"][api]) for api, rate in self.base.mixed_load.items()]
        samples = [dict(phase="sample", missed_intervals="0", late_s=".02", errors="",
                        jvm_cpu_pct="220", mysql_cpu_pct="80", k6_cpu_pct="15",
                        hikari_pending="2") for _ in range(12)]
        samples[0]["hikari_pending"] = ""
        with patch.object(tuning, "rows", side_effect=[summary, samples]):
            _, stats = tuning.measure(self.output, self.base)
        self.assertEqual(stats["missing_hikari_pending"], 1)
        self.assertEqual(stats["hikari_pending"], 2)
        self.assertEqual(stats["cpu_cost"], 1)
        for row in samples[:3]:
            row["hikari_pending"] = ""
        with patch.object(tuning, "rows", side_effect=[summary, samples]), \
                self.assertRaisesRegex(ValueError, "pending"):
            tuning.measure(self.output, self.base)

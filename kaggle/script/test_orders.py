from copy import deepcopy
from contextlib import contextmanager
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

import benchmark
from fixtures import Fixture, checkout_report
from runner import Config


class OrderTests(unittest.TestCase):
    def test_config_rejects_invalid_queries_and_repeated_checkout(self):
        for kwargs in [dict(order_size=101), dict(order_page=-1), dict(order_page=2147483647),
                       dict(order_count=-1), dict(order_statuses=[]), dict(order_status="DONE"),
                       dict(menu_extra=True), dict(order_type="OTHER"), dict(checkout_mode="invalid"),
                       dict(apis=["checkout", "foods"]), dict(apis=["checkout"], mixed_load={"foods": 1, "cart": 1}),
                       dict(apis=["checkout"], executor="constant-arrival-rate")]:
            with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                Config(**kwargs)

    def test_status_distribution_pagination_and_employee_queue(self):
        for status, kind, total, ids in [
            ("PENDING", "DELIVERY", 4, [10005, 10004]),
            ("COMPLETED", "", 4, [10006, 10003]),
            ("", "", 8, [10008, 10007]),
        ]:
            config = Config(apis=["orders"], order_count=12, order_statuses=["PENDING", "PENDING", "COMPLETED"],
                            order_size=2, order_page=1, order_status=status, order_type=kind)
            fixture = Fixture(config, "db", StringIO())
            fixture.prepare_orders(dict(orders=[], order_items=[], foods=[[1, 1, "Soup", None, "10.00"]]))
            self.assertEqual(fixture.page["totalElements"], total)
            self.assertEqual([row[0] for row in fixture.page["content"]], ids)
            self.assertEqual("orderType=" in fixture.order_query, bool(kind))
            self.assertEqual("status=" in fixture.order_query, bool(status))

    def test_checkout_same_menu_and_disjoint_food_sets(self):
        for mode in ("same", "distinct"):
            fixture = Fixture(Config(apis=["checkout"], levels=[3], checkout_mode=mode, cart_size=10,
                                     menu_extra=100), "db", StringIO())
            self.assertEqual(fixture.config.executor, "per-vu-iterations")
            self.assertEqual(len(fixture.extra_foods), 130)
            foods = [{row[2] for row in fixture.items(user)} for user in fixture.customers]
            self.assertEqual(len(set.union(*foods)), 10 if mode == "same" else 30)

    def test_data_mismatch_fails_even_if_k6_passes(self):
        config = Config(apis=["checkout"])
        result = dict(requests=1, successful_requests=1, rejected_requests=0, error_requests=0,
                      status_counts={"201": 1}, error_code_counts={}, rps=1, successful_rps=1, check_rate=1,
                      thresholds_passed=True, dropped_iterations=0, data_errors=1, warmup_data_errors=0)
        for key in ("p50_ms", "p90_ms", "p95_ms", "p99_ms", "max_ms"):
            result[key] = result["successful_" + key] = 1
        self.assertFalse(benchmark.result_row("checkout", {"vus": 1}, config, result)["passed"])
        result.update(data_errors=0, warmup_data_errors=1)
        self.assertTrue(benchmark.result_row("checkout", {"vus": 1}, config, result)["passed"])

    def test_checkout_checks_each_purchase_and_preserves_failed_cart(self):
        before = dict(orders=[], order_items=[], carts=[[1, 1], [2, 2]],
                      cart_items=[[10, 1, 4, 2], [11, 2, 4, 2]],
                      foods=[[4, 1, "Soup", None, "10.00", None, 4, "ACTIVE"]])
        result = dict(requests=2, successful_requests=1,
                      receipts=[dict(user=1, order=7, count=1), dict(user=2, order=0, count=1)])
        after = deepcopy(before)
        after["cart_items"].pop(0)
        after["foods"][0][6] = 2
        after["orders"] = [[7, 1, "PENDING", "DINE_IN", "A", None, None, None, "CASH",
                            None, None, None, None, "timestamp"]]
        after["order_items"] = [[9, 7, 4, "Soup", "10.00", 2]]
        self.assertFalse(checkout_report(before, after, result, [1, 2])["errors"])
        for table in after:
            with self.subTest(table=table):
                broken = deepcopy(after)
                broken[table].pop()
                self.assertTrue(checkout_report(before, broken, result, [1, 2])["errors"])
        result["receipts"][1]["user"] = 1
        self.assertTrue(checkout_report(before, after, result, [1, 2])["errors"])

    def test_mixed_checkout_checks_only_checkout_buyers_and_tracks_food_stock(self):
        loads = {"checkout": 2, "foods": 5, "cart": 3}
        config = Config(mixed_load=loads, executor="constant-arrival-rate", arrival_vus=2, cart_size=2)
        self.assertEqual(config.account_count, 6)
        fixture = Fixture(config, "db", StringIO())
        self.assertTrue(fixture.checkout)
        self.assertEqual(fixture.foods, [10001, 10002])
        self.assertEqual(len(fixture.extra_foods), 12)
        fixture.before = dict(
            orders=[], order_items=[], carts=[[u, u] for u in range(10001, 10007)],
            cart_items=[item for u in range(10001, 10007) for item in fixture.items(u)],
            foods=[[fid, 1, f"Benchmark food {fid}", None, "50000.00", None, fixture.stock, "ACTIVE"]
                   for fid in range(10001, 10013)],
        )
        # Simulated mixed run where VUs 10003 and 10004 are assigned to checkout
        result = dict(
            requests=2, successful_requests=1,
            receipts=[dict(user=10003, order=50, count=1), dict(user=10004, order=0, count=1)],
        )
        after = deepcopy(fixture.before)
        after["cart_items"] = [r for r in after["cart_items"] if r[1] != 10003]
        sold_foods = {r[2]: r[3] for r in fixture.items(10003)}
        for row in after["foods"]:
            if row[0] in sold_foods:
                row[6] -= sold_foods[row[0]]
        after["orders"] = [[50, 10003, "PENDING", "DINE_IN", "A", None, None, None, "CASH",
                            None, None, None, None, "timestamp"]]
        after["order_items"] = [[100 + i, 50, r[2], f"Benchmark food {r[2]}", "50000.00", r[3]]
                                for i, r in enumerate(fixture.items(10003))]
        with TemporaryDirectory() as tmp, patch("fixtures.read_rows", return_value=after):
            errors = fixture.check_checkout(result, 2, Path(tmp) / "mixed-correctness.json")
            self.assertEqual(errors, 0)

    def test_mixed_checkout_burst_is_not_counted_as_arrival_rate(self):
        config = Config(mixed_load={"checkout": 2, "foods": 5, "cart": 3},
                        executor="constant-arrival-rate", arrival_vus=1, duration="1s", warmup="0s")
        results = {}
        for api in config.mixed_load:
            result = dict(requests=1, successful_requests=1, rejected_requests=0, error_requests=0,
                          status_counts={"201" if api == "checkout" else "200": 1}, error_code_counts={},
                          rps=1, successful_rps=1, check_rate=1, thresholds_passed=True, dropped_iterations=0)
            for key in ("p50_ms", "p90_ms", "p95_ms", "p99_ms", "max_ms"):
                result[key] = result["successful_" + key] = 1
            results[api] = result
        results["checkout"]["receipts"] = []
        fixture = Mock(database="db", active_ids=[1], foods=[1], admin_token="admin",
                       accounts=[{"itemId": 1}])
        fixture.check_checkout.return_value = 0

        @contextmanager
        def k6(command, **kwargs):
            workload = json.loads(kwargs["env"]["WORKLOAD"])
            self.assertEqual(workload["checkout"]["vus"], 2)
            self.assertIsNone(workload["checkout"]["target"])
            kwargs["stdout"].write(json.dumps(results))
            yield Mock(returncode=0)

        session = Mock()
        with TemporaryDirectory() as tmp, patch("benchmark.managed_process", k6), \
                patch("benchmark.telemetry.collect", return_value={}), patch("benchmark.telemetry.monitor") as monitor:
            rows = benchmark.run_case(session, config.mixed_load, config, Mock(), Path(tmp) / "accounts.json",
                                      fixture, Path(tmp), {})
        self.assertEqual(monitor.call_args.args[-1], 8)  # Foods + Cart RPS, excluding two Checkout buyers.
        checkout = next(row for row in rows if row["api"] == "checkout")
        self.assertEqual(checkout["executor"], "per-vu-iterations")
        self.assertIsNone(checkout["target_rps"])
        self.assertIsNone(checkout["load_met"])
        self.assertEqual(fixture.check_checkout.call_args.args[1], 2)
        fixture.restore_checkout.assert_called_once_with(session)

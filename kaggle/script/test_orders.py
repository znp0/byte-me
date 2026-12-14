from copy import deepcopy
from io import StringIO
import unittest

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

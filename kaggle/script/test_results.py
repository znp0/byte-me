from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from threading import Thread
import time
import unittest

import benchmark
from runner import Config


class SummaryTests(unittest.TestCase):
    def test_missing_request_is_a_runner_error(self):
        with self.assertRaisesRegex(ValueError, "Inconsistent"):
            benchmark.validate_result(dict(requests=2, successful_requests=1, rejected_requests=0,
                                           error_requests=0, status_counts={"200": 1}, error_code_counts={}))


@unittest.skipUnless(shutil.which("k6"), "k6 not installed")
class K6ResultsTests(unittest.TestCase):
    def measure(self, responses, api="foods"):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                status, body = responses[self.server.index % len(responses)]
                self.server.index += 1
                if status == 0:
                    self.close_connection = True
                    return
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                if status == 302:
                    self.send_header("Location", "/redirected")
                self.end_headers()
                self.wfile.write(body.encode())

            do_PUT = do_GET

            def log_message(self, *args):
                pass

        with TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Handler) as server:
            server.index = 0
            accounts = Path(tmp) / "accounts.json"
            accounts.write_text(json.dumps([{"userId": 1, "itemId": 7, "email": "test@example.org"}]))
            spec = dict(method="PUT" if api == "cart_write" else "GET", vus=1, target=1,
                        expected=[1], url=f"http://127.0.0.1:{server.server_port}/test")
            env = dict(os.environ, API=api, WORKLOAD=json.dumps({api: spec}),
                       DURATION="5s", ACCOUNTS_FILE=str(accounts))
            thread = Thread(target=server.serve_forever, args=(0.05,))
            thread.start()
            try:
                result = subprocess.run(["k6", "run", "--quiet", "--no-usage-report",
                                         "--iterations", str(len(responses)), Path(__file__).with_name("load.js")],
                                        capture_output=True, timeout=20, env=env, text=True)
            finally:
                server.shutdown()
                thread.join()
        self.assertEqual(result.returncode, 99, result.stderr)
        summary = json.loads(result.stdout)
        benchmark.validate_result(summary)
        return summary

    def test_cart_mode_selects_the_token_and_item_together(self):
        seen = set()

        class Handler(BaseHTTPRequestHandler):
            def do_PUT(self):
                seen.add((self.path, self.headers["Authorization"]))
                self.send_response(503)
                self.end_headers()

            def log_message(self, *args):
                pass

        with TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Handler) as server:
            accounts = Path(tmp) / "accounts.json"
            accounts.write_text(json.dumps([dict(itemId=i, token=str(i)) for i in (7, 8)]))
            url = f"http://127.0.0.1:{server.server_port}/api/cart/items/{{cartItemId}}"
            spec = dict(url=url, method="PUT", vus=2, target=2, expected=[1])
            thread = Thread(target=server.serve_forever, args=(0.05,))
            thread.start()
            try:
                for mode, ids in [("shared", [7]), ("independent", [7, 8])]:
                    seen.clear()
                    env = dict(os.environ, API="cart_write", EXECUTOR="constant-vus", CART_MODE=mode,
                               DURATION="1s", ACCOUNTS_FILE=str(accounts),
                               WORKLOAD=json.dumps({"cart_write": spec}))
                    result = subprocess.run(["k6", "run", "--quiet", "--no-usage-report",
                                             Path(__file__).with_name("load.js")],
                                            capture_output=True, timeout=20, env=env, text=True)
                    self.assertEqual(result.returncode, 99, result.stderr)
                    self.assertEqual(seen, {(f"/api/cart/items/{i}", f"Bearer {i}") for i in ids})
            finally:
                server.shutdown()
                thread.join()

    def test_mixed_arrival_reports_separate_results_and_dropped_iterations(self):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                # Keep the sole Cart VU busy long enough to miss scheduled iterations.
                if self.path == "/cart":
                    time.sleep(0.04)
                    self.send_response(503)
                else:
                    self.send_response(200)
                self.end_headers()
                self.wfile.write(b"[]")

            def log_message(self, *args):
                pass

        with TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Handler) as server:
            accounts = Path(tmp) / "accounts.json"
            accounts.write_text("[{}, {}]")
            loads = {"foods": 4, "cart": 100}
            config = Config(mixed_load=loads, arrival_vus=1, executor="constant-arrival-rate", duration="1s")
            workload = {api: dict(method="GET", vus=1, target=rate, expected=[],
                                  url=f"http://127.0.0.1:{server.server_port}/{api}")
                        for api, rate in loads.items()}
            env = dict(os.environ, API="mixed", EXECUTOR=config.executor, DURATION=config.duration,
                       WORKLOAD=json.dumps(workload), ACCOUNTS_FILE=str(accounts))
            thread = Thread(target=server.serve_forever, args=(0.05,))
            thread.start()
            try:
                result = subprocess.run(["k6", "run", "--quiet", "--no-usage-report",
                                         Path(__file__).with_name("mixed.js")],
                                        capture_output=True, timeout=20, env=env, text=True)
            finally:
                server.shutdown()
                thread.join()
        self.assertEqual(result.returncode, 99, result.stderr)
        data = json.loads(result.stdout)
        cart = benchmark.result_row("cart", workload["cart"], config, data["cart"])
        foods = benchmark.result_row("foods", workload["foods"], config, data["foods"])
        self.assertEqual(cart["target_iterations"], 100)
        self.assertGreater(cart["dropped_iterations"], 0)
        self.assertEqual(cart["load_met"], 0)
        self.assertFalse(cart["passed"])
        self.assertEqual(cart["status_counts"], {"503": cart["requests"]})
        self.assertEqual(foods["successful_requests"], foods["requests"])
        self.assertEqual(foods["rejected_requests"], 0)
        self.assertEqual(foods["target_rps"], 4)

    def test_status_error_codes_and_successful_throughput(self):
        valid = '[{"id":1,"name":"Soup","price":25,"stockQuantity":4,"status":"ACTIVE"}]'
        result = self.measure([(200, valid), (200, "[]"), (200, "bad json"),
                               (429, '{"code":"RATE_LIMITED"}'), (503, "unavailable"),
                               (401, '{"code":"UNAUTHENTICATED"}'), (302, ""), (201, valid)])
        self.assertEqual(result["status_counts"], {"200": 3, "429": 1, "503": 1, "401": 1, "302": 1, "201": 1})
        self.assertEqual(result["error_code_counts"], {"INVALID_JSON": 1, "INVALID_BODY": 1,
                         "RATE_LIMITED": 1, "HTTP_503": 1, "UNAUTHENTICATED": 1, "HTTP_302": 1, "HTTP_201": 1})
        self.assertEqual(result["successful_requests"], 1)
        self.assertEqual(result["rejected_requests"], 2)
        self.assertEqual(result["error_requests"], 5)
        self.assertAlmostEqual(result["successful_rps"], result["rps"] / 8)
        self.assertEqual(result["successful_p95_ms"], result["successful_max_ms"])

    def test_mixed_checkout_burst_and_distinct_carts_with_partial_or_no_success(self):
        for accepted in (1, 0):
            with self.subTest(accepted=accepted):
                buyers, readers = [], set()

                class Handler(BaseHTTPRequestHandler):
                    def respond(self, status, body):
                        self.send_response(status)
                        self.send_header("Content-Type", "application/json")
                        self.end_headers()
                        self.wfile.write(json.dumps(body).encode())

                    def do_POST(self):
                        self.rfile.read(int(self.headers["Content-Length"]))
                        user = int(self.headers["Authorization"].removeprefix("Bearer "))
                        buyers.append(user)
                        if len(buyers) > accepted:
                            self.respond(503, {"code": "CHECKOUT_OVERLOADED"})
                            return
                        self.respond(201, dict(id=100 + user, userId=user, status="PENDING",
                            orderType="DINE_IN", tableNumber="A", paymentMethod="CASH", totalAmount=100000,
                            items=[dict(foodId=10000 + user, foodName=f"Benchmark food {10000 + user}",
                                        unitPrice=50000, quantity=2, lineTotal=100000)]))

                    def do_GET(self):
                        if self.path == "/api/foods":
                            self.respond(200, [])
                            return
                        user = int(self.headers["Authorization"].removeprefix("Bearer "))
                        readers.add(user)
                        self.respond(200, dict(id=user, userId=user, items=[dict(id=user, quantity=2,
                            food=dict(id=10000 + user, name="Food", status="ACTIVE", price=50000,
                                      stockQuantity=10))]))

                    def log_message(self, *args):
                        pass

                config = Config(mixed_load={"checkout": 2, "foods": 2, "cart": 2},
                                executor="constant-arrival-rate", arrival_vus=1, duration="1s")
                with TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Handler) as server:
                    accounts = Path(tmp) / "accounts.json"
                    accounts.write_text(json.dumps([dict(userId=user, itemId=user, token=str(user),
                        items=[[10000 + user, 2]]) for user in range(1, config.account_count + 1)]))
                    workload = {api: dict(method="POST" if api == "checkout" else "GET",
                        vus=2 if api == "checkout" else 1, target=None if api == "checkout" else rate,
                        expected=[] if api == "foods" else [9999],
                        url=f"http://127.0.0.1:{server.server_port}/api/{'orders' if api == 'checkout' else api}")
                        for api, rate in config.mixed_load.items()}
                    env = dict(os.environ, API="mixed", EXECUTOR=config.executor, DURATION=config.duration,
                               WORKLOAD=json.dumps(workload), ACCOUNTS_FILE=str(accounts))
                    thread = Thread(target=server.serve_forever, args=(0.05,))
                    thread.start()
                    try:
                        result = subprocess.run(["k6", "run", "--quiet", "--no-usage-report",
                            Path(__file__).with_name("mixed.js")], capture_output=True, timeout=20,
                            env=env, text=True)
                    finally:
                        server.shutdown()
                        thread.join()
                self.assertEqual(result.returncode, 99, result.stderr)
                data = json.loads(result.stdout)
                rows = {api: benchmark.result_row(api, workload[api], config, value)
                        for api, value in data.items()}
                checkout = rows["checkout"]
                self.assertEqual(checkout["executor"], "per-vu-iterations")
                self.assertIsNone(checkout["target_rps"])
                self.assertEqual(checkout["requests"], 2)
                self.assertEqual(checkout["successful_requests"], accepted)
                self.assertEqual(checkout["error_code_counts"], {"CHECKOUT_OVERLOADED": 2 - accepted})
                self.assertEqual(len({r["user"] for r in checkout["receipts"]}), 2)
                if not accepted:
                    self.assertIsNone(checkout["successful_p95_ms"])
                for api in ("foods", "cart"):
                    self.assertEqual(rows[api]["successful_requests"], rows[api]["requests"])
                    self.assertEqual(rows[api]["load_met"], 1)
                self.assertEqual(len(readers), 1)
                self.assertTrue(readers.isdisjoint(buyers))

    def test_no_success_has_no_percentiles(self):
        result = self.measure([(503, '{"code":"BUSY"}'), (429, '{"code":"BUSY"}')])
        self.assertEqual(result["successful_rps"], 0)
        self.assertIsNone(result["successful_p95_ms"])
        self.assertEqual(result["error_code_counts"], {"BUSY": 2})
        self.assertEqual(result["error_requests"], 0)

    def test_wrong_cart_quantity_and_owner(self):
        cart = {"id": 1, "userId": 1, "items": [
            {"id": 7, "quantity": 2, "food": {"id": 1, "name": "Soup", "status": "ACTIVE",
                                             "price": 25, "stockQuantity": 4}}]}
        # First PUT asks for 1, second asks for 2 but gets someone else's cart.
        result = self.measure([(200, json.dumps(cart)), (200, json.dumps(dict(cart, userId=2)))],
                              api="cart_write")
        self.assertEqual(result["error_code_counts"], {"INVALID_BODY": 2})
        self.assertEqual(result["successful_requests"], 0)
        self.assertEqual(result["failed"], 0)

    def test_transport_failure(self):
        result = self.measure([(0, "")])
        self.assertEqual(result["status_counts"], {"0": 1})
        self.assertEqual(result["error_requests"], 1)
        self.assertTrue(next(iter(result["error_code_counts"])).startswith("TRANSPORT_"))

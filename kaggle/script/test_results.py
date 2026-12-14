from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from threading import Thread
import unittest

import benchmark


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
            env = dict(os.environ, API=api, METHOD="PUT" if api == "cart_write" else "GET", USERS="1", DURATION="5s",
                       ACCOUNTS_FILE=str(accounts), EXPECTED_FOODS="[1]",
                       URL=f"http://127.0.0.1:{server.server_port}/test")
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

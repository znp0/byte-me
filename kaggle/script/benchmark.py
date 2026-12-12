"""Run isolated k6 workloads against the seeded ByteMe benchmark instance."""
import csv
import json
import os
from pathlib import Path
import subprocess
import time

import requests

BASE = os.getenv("BENCHMARK_URL", "http://127.0.0.1:8080")
CASES = [
    ("foods", "GET", "/api/foods"),
    ("search", "GET", "/api/foods/search?q=ph%E1%BB%9F"),
    ("cart", "GET", "/api/cart"),
    ("login", "POST", "/api/auth/token"),
    ("cart_write", "PUT", "/api/cart/items/1"),
]
SQL = """
SELECT COALESCE(SUM(COUNT_STAR), 0), COALESCE(SUM(SUM_TIMER_WAIT), 0)
FROM performance_schema.events_statements_summary_by_digest
WHERE SCHEMA_NAME = 'starter'
  AND DIGEST_TEXT REGEXP '^(SELECT|INSERT|UPDATE|DELETE) '
"""


def sql_counters():
    output = subprocess.check_output(["mysql", "-N", "-B", "-e", SQL], text=True)
    return tuple(map(int, output.split()))


def metric(session, name, tags=()):
    response = session.get(BASE + "/actuator/metrics/" + name,
                           params=[("tag", tag) for tag in tags], timeout=30)
    response.raise_for_status()
    return {m["statistic"]: m["value"] for m in response.json()["measurements"]}


def snapshot(session, tags):
    http = metric(session, "http.server.requests", tags)
    cpu = metric(session, "process.cpu.usage")["VALUE"]
    pending = metric(session, "hikaricp.connections.pending")["VALUE"]
    count, elapsed = sql_counters()
    return time.monotonic(), http, cpu, pending, count, elapsed


def run_case(session, case, users, duration, samples):
    name, method, path = case
    url = BASE + path
    uri = path.split("?")[0]
    if method == "PUT":
        uri = "/api/cart/items/{cartItemId}"
    tags = ["method:" + method, "uri:" + uri]
    # Register the route meter before taking deltas. Login already ran for the token.
    if method != "POST":
        warmup = session.request(method, url, json={"quantity": 2} if method == "PUT" else None, timeout=30)
        warmup.raise_for_status()

    env = dict(os.environ, USERS=str(users), DURATION=duration, URL=url, METHOD=method,
               TOKEN=session.headers["Authorization"].split()[1] if path.startswith("/api/cart") else "")
    before = snapshot(session, tags)
    command = ["k6", "run", "--quiet", str(Path(__file__).with_name("load.js"))]
    with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, text=True) as process:
        try:
            while True:
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    pass
                after = snapshot(session, tags)
                timestamp, http, cpu, pending, count, elapsed = after
                seconds = timestamp - before[0]
                requests_done = http["COUNT"] - before[1]["COUNT"]
                queries = count - before[4]
                # Performance Schema reports picoseconds. Both timers are cumulative.
                samples.writerow([name, users, time.time(), seconds, cpu * 100, pending,
                                  requests_done / seconds,
                                  (http["TOTAL_TIME"] - before[1]["TOTAL_TIME"]) * 1000 / requests_done
                                  if requests_done else None,
                                  queries, (elapsed - before[5]) / 1e9 / queries if queries else None])
                before = after
                if process.returncode is not None:
                    break
        finally:
            if process.poll() is None:
                process.terminate()
        # k6 returns 99 for a missed performance threshold. Keep the measurements.
        if process.returncode not in (0, 99):
            raise subprocess.CalledProcessError(process.returncode, command)
        result = json.load(process.stdout)
    return dict(api=name, vus=users, duration=duration, passed=process.returncode == 0, **result)


def run(output, levels=(50, 200, 500), duration="60s"):
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    with requests.Session() as session, (output / "server.csv").open("w", buffering=1) as server, \
            (output / "summary.csv").open("w", buffering=1) as summary:
        login = session.post(BASE + "/api/auth/token", timeout=30, json={
            "email": "an.customer@byteme.example", "password": "ByteMeDemo!2026"})
        login.raise_for_status()
        session.headers["Authorization"] = "Bearer " + login.json()["accessToken"]
        samples = csv.writer(server)
        samples.writerow(["api", "vus", "timestamp", "interval_s", "jvm_cpu_pct", "hikari_pending",
                          "server_rps", "server_avg_ms", "sql_count", "sql_avg_ms"])
        writer = None
        for case in CASES:
            for users in levels:
                result = run_case(session, case, users, duration, samples)
                if writer is None:
                    writer = csv.DictWriter(summary, fieldnames=result)
                    writer.writeheader()
                writer.writerow(result)
                print(result, flush=True)

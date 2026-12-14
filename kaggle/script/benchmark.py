"""Run isolated k6 workloads against the seeded ByteMe benchmark instance."""
from contextlib import contextmanager
import csv
import json
import math
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import time

import requests

from fixtures import Fixture

CASES = [
    ("foods", "GET", "/api/foods"),
    ("search", "GET", "/api/foods/search?q=ph%E1%BB%9F"),
    ("cart", "GET", "/api/cart"),
    ("login", "POST", "/api/auth/token"),
    ("cart_write", "PUT", "/api/cart/items/{cartItemId}"),
]
SQL = """
SELECT COALESCE(SUM(COUNT_STAR), 0), COALESCE(SUM(SUM_TIMER_WAIT), 0)
FROM performance_schema.events_statements_summary_by_digest
WHERE SCHEMA_NAME = DATABASE()
  AND DIGEST_TEXT REGEXP '^(SELECT|INSERT|UPDATE|DELETE) '
"""


def sql_counters(database):
    output = subprocess.check_output(["mysql", database, "-N", "-B", "-e", SQL], text=True)
    return tuple(map(int, output.split()))


def metric(session, metrics_url, name, tags=()):
    response = session.get(metrics_url + "/actuator/metrics/" + name,
                           params=[("tag", tag) for tag in tags], timeout=30)
    response.raise_for_status()
    return {m["statistic"]: m["value"] for m in response.json()["measurements"]}


def snapshot(session, tags, metrics_url, database):
    http = metric(session, metrics_url, "http.server.requests", tags)
    cpu = metric(session, metrics_url, "process.cpu.usage")["VALUE"]
    pending = metric(session, metrics_url, "hikaricp.connections.pending")["VALUE"]
    count, elapsed = sql_counters(database)
    return time.monotonic(), http, cpu, pending, count, elapsed


@contextmanager
def managed_process(command, **kwargs):
    process = subprocess.Popen(command, **kwargs)
    try:
        yield process
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def validate_result(result):
    """Missing samples or inconsistent summaries indicate a broken measurement."""
    total = result["requests"]
    success = result["successful_requests"]
    rejected = result["rejected_requests"]
    errors = result["error_requests"]
    statuses = result["status_counts"]
    codes = result["error_code_counts"]
    if (total <= 0 or any(type(n) is not int or n < 0 for n in
                          (total, success, rejected, errors, *statuses.values(), *codes.values()))
            or success + rejected + errors != total or sum(statuses.values()) != total
            or rejected != statuses.get("429", 0) + statuses.get("503", 0)
            or sum(codes.values()) != rejected + errors
            or not math.isclose(result["successful_rps"], result["rps"] * success / total)
            or not math.isclose(result["check_rate"], success / total)):
        raise ValueError("Inconsistent k6 request counts or rates")
    for key in ("p50_ms", "p90_ms", "p95_ms", "p99_ms", "max_ms"):
        if not math.isfinite(result[key]) or result[key] < 0:
            raise ValueError(f"Invalid latency: {key}")
        value = result["successful_" + key]
        if (success and (not math.isfinite(value) or value < 0)) or (not success and value is not None):
            raise ValueError(f"Invalid successful latency: {key}")


def run_case(session, case, users, config, samples, accounts_file, fixture, output):
    database = fixture.database
    name, method, path = case
    url = config.app_url + path
    metrics_url = config.metrics_url
    tags = ["method:" + method, "uri:" + path.split("?")[0]]
    # Register the route meter before taking deltas. Login already ran during setup.
    if method != "POST":
        warmup = session.request(method, url.format(cartItemId=fixture.accounts[0]["itemId"]),
                                 json={"quantity": 2} if method == "PUT" else None, timeout=30)
        warmup.raise_for_status()

    expected = {"foods": fixture.active_ids, "search": fixture.search_ids}.get(name, fixture.foods)
    env = dict(os.environ, API=name, EXPECTED_FOODS=json.dumps(expected), USERS=str(users), DURATION=config.duration, URL=url, METHOD=method,
               ACCOUNTS_FILE=str(accounts_file))
    command = ["k6", "run", "--quiet", str(Path(__file__).with_name("load.js"))]
    prefix = f"{name}-{users}"
    if config.warmup != "0s":
        with (output / f"{prefix}-warmup.log").open("w") as log, managed_process(
                command, env=dict(env, DURATION=config.warmup), stdout=log, stderr=subprocess.STDOUT) as warm:
            if warm.wait() not in (0, 99):
                raise subprocess.CalledProcessError(warm.returncode, command)

    if name == "cart_write":
        fixture.reset(session)
    else:
        fixture.verify_data()
    before = snapshot(session, tags, metrics_url, database)
    with (output / f"{prefix}-k6.log").open("w") as log, (output / f"{prefix}.json").open("w+") as raw, \
            managed_process(command, env=env, stdout=raw, stderr=log) as process:
        while True:
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                pass
            after = snapshot(session, tags, metrics_url, database)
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
        # k6 returns 99 for a missed performance threshold. Keep the measurements.
        if process.returncode not in (0, 99):
            raise subprocess.CalledProcessError(process.returncode, command)
        raw.seek(0)
        result = json.load(raw)
        validate_result(result)
    return dict(api=name, vus=users, duration=config.duration, passed=process.returncode == 0, **result)


def run(output, config, database, log, reference):
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory() as tmp, requests.Session() as session, (output / "server.csv").open("w", buffering=1) as server, \
            (output / "summary.csv").open("w", buffering=1) as summary:
        fixture = Fixture(config, database, log)
        fixture.create()
        fixture.authorize(session)
        if reference is not None and reference != fixture.reference:
            raise ValueError("Fixture differs from the first repetition")
        accounts = fixture.accounts
        # Actuator metrics require authentication. k6 selects its own token per VU.
        session.headers["Authorization"] = "Bearer " + accounts[0]["token"]
        accounts_file = Path(tmp) / "accounts.json"
        accounts_file.write_text(json.dumps(accounts))
        samples = csv.writer(server)
        samples.writerow(["api", "vus", "timestamp", "interval_s", "jvm_cpu_pct", "hikari_pending",
                          "server_rps", "server_avg_ms", "sql_count", "sql_avg_ms"])
        writer = None
        cases = {case[0]: case for case in CASES}
        for api in config.apis:
            for users in config.levels:
                print(api, users, file=log, flush=True)
                result = run_case(session, cases[api], users, config, samples, accounts_file,
                                  fixture, output)
                if api == "cart_write":
                    fixture.reset(session)
                if writer is None:
                    writer = csv.DictWriter(summary, fieldnames=result)
                    writer.writeheader()
                writer.writerow({key: json.dumps(value, sort_keys=True) if isinstance(value, dict) else value
                                 for key, value in result.items()})
                print(result, flush=True)
        return fixture.reference

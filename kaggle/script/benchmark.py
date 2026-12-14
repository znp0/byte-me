"""Run isolated k6 workloads against the seeded ByteMe benchmark instance."""
from contextlib import contextmanager
import csv
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import time

import requests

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


def prepare_accounts(session, count, app_url, database, log):
    # Only run against a fresh benchmark DB. Clone the three items in the seed cart.
    ids = ",".join(f"({10000 + i})" for i in range(1, count + 1))
    sql = f"""
    CREATE TEMPORARY TABLE benchmark_ids (id BIGINT PRIMARY KEY);
    INSERT INTO benchmark_ids VALUES {ids};
    START TRANSACTION;
    INSERT INTO users (id, full_name, email, phone, password_hash, role, status, created_at, updated_at)
    SELECT b.id, CONCAT('Benchmark ', b.id), CONCAT('vu', b.id, '@byteme.example'),
           CONCAT('09', LPAD(b.id, 8, '0')), u.password_hash, 'CUSTOMER', 'ACTIVE', NOW(), NOW()
    FROM benchmark_ids b CROSS JOIN users u WHERE u.id = 4;
    INSERT INTO carts (id, user_id, created_at, updated_at)
    SELECT id, id, NOW(), NOW() FROM benchmark_ids;
    INSERT INTO cart_items (cart_id, food_id, quantity, created_at, updated_at)
    SELECT b.id, i.food_id, i.quantity, NOW(), NOW()
    FROM benchmark_ids b CROSS JOIN cart_items i WHERE i.cart_id = 1 ORDER BY b.id, i.id;
    COMMIT;
    """
    subprocess.run(["mysql", database], stderr=log, input=sql, text=True, check=True)
    accounts = []
    for user_id in range(10001, 10001 + count):
        email = f"vu{user_id}@byteme.example"
        login = session.post(app_url + "/api/auth/token", timeout=30,
                             json={"email": email, "password": "ByteMeDemo!2026"})
        login.raise_for_status()
        token = login.json()["accessToken"]
        response = session.get(app_url + "/api/cart", headers={"Authorization": "Bearer " + token}, timeout=30)
        response.raise_for_status()
        cart = response.json()
        if cart["userId"] != user_id or cart["id"] != user_id or len(cart["items"]) != 3:
            raise ValueError(f"Unexpected cart for {email}")
        item = next(i for i in cart["items"] if i["food"]["id"] == 1)
        accounts.append({"email": email, "token": token, "itemId": item["id"]})
    if len({a["itemId"] for a in accounts}) != count:
        raise ValueError("Cart items must be unique per VU")
    print(f"Verified {count} accounts with independent carts and items", flush=True)
    return accounts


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


def run_case(session, case, users, config, samples, accounts_file, first, database, output):
    name, method, path = case
    url = config.app_url + path
    metrics_url = config.metrics_url
    tags = ["method:" + method, "uri:" + path.split("?")[0]]
    # Register the route meter before taking deltas. Login already ran during setup.
    if method != "POST":
        warmup = session.request(method, url.format(cartItemId=first["itemId"]),
                                 json={"quantity": 2} if method == "PUT" else None, timeout=30)
        warmup.raise_for_status()

    env = dict(os.environ, USERS=str(users), DURATION=config.duration, URL=url, METHOD=method,
               ACCOUNTS_FILE=str(accounts_file))
    command = ["k6", "run", "--quiet", str(Path(__file__).with_name("load.js"))]
    prefix = f"{name}-{users}"
    if config.warmup != "0s":
        with (output / f"{prefix}-warmup.log").open("w") as log, managed_process(
                command, env=dict(env, DURATION=config.warmup), stdout=log, stderr=subprocess.STDOUT) as warm:
            if warm.wait() not in (0, 99):
                raise subprocess.CalledProcessError(warm.returncode, command)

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
    return dict(api=name, vus=users, duration=config.duration, passed=process.returncode == 0, **result)


def run(output, config, database, log):
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory() as tmp, requests.Session() as session, (output / "server.csv").open("w", buffering=1) as server, \
            (output / "summary.csv").open("w", buffering=1) as summary:
        accounts = prepare_accounts(session, max(config.levels), config.app_url, database, log)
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
                                  accounts[0], database, output)
                if writer is None:
                    writer = csv.DictWriter(summary, fieldnames=result)
                    writer.writeheader()
                writer.writerow(result)
                print(result, flush=True)

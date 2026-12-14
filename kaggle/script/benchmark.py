"""Run isolated k6 workloads against the seeded ByteMe benchmark instance."""
from contextlib import contextmanager
import csv
import json
import math
import os
from pathlib import Path
import subprocess
import time
from tempfile import TemporaryDirectory
from concurrent.futures import ThreadPoolExecutor

import requests

import telemetry
from fixtures import Fixture

CASES = [
    ("foods", "GET", "/api/foods"),
    ("search", "GET", "/api/foods/search?q=ph%E1%BB%9F"),
    ("cart", "GET", "/api/cart"),
    ("login", "POST", "/api/auth/token"),
    ("cart_write", "PUT", "/api/cart/items/{cartItemId}"),
]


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


def run_case(session, case, users, config, samples, accounts_file, fixture, output, pids):
    database = fixture.database
    name, method, path = case
    url = config.app_url + path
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
    headers = {"Authorization": session.headers["Authorization"]}
    with ThreadPoolExecutor(max_workers=3) as pool, (output / f"{prefix}-k6.log").open("w") as log, \
            (output / f"{prefix}.json").open("w+") as raw:
        errors = []
        before = telemetry.collect(pool, config, database, headers, tags, errors)
        with managed_process(command, env=env, stdout=raw, stderr=log) as process:
            telemetry.monitor(process, samples, name, users, config, database, headers, tags, pids,
                              pool, (errors, before))
        # k6 returns 99 for a missed performance threshold. Keep the measurements.
        if process.returncode not in (0, 99):
            raise subprocess.CalledProcessError(process.returncode, command)
        raw.seek(0)
        result = json.load(raw)
        validate_result(result)
    return dict(api=name, vus=users, duration=config.duration, passed=process.returncode == 0, **result)


def run(output, config, database, log, reference, jvm_pid):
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
        samples = csv.DictWriter(server, fieldnames=telemetry.FIELDS)
        samples.writeheader()
        errors = []
        pids = {"jvm": jvm_pid, "mysql": telemetry.attempt(errors, "mysql_pid", telemetry.mysql_pid,
                                                          config.sample_timeout_s)}
        if errors:
            print(*errors, file=log)
        writer = None
        cases = {case[0]: case for case in CASES}
        for api in config.apis:
            for users in config.levels:
                if writer is not None:
                    time.sleep(config.cooldown_s)
                print(api, users, file=log, flush=True)
                result = run_case(session, cases[api], users, config, samples, accounts_file,
                                  fixture, output, pids)
                if api == "cart_write":
                    fixture.reset(session)
                if writer is None:
                    writer = csv.DictWriter(summary, fieldnames=result)
                    writer.writeheader()
                writer.writerow({key: json.dumps(value, sort_keys=True) if isinstance(value, dict) else value
                                 for key, value in result.items()})
                print(result, flush=True)
        return fixture.reference

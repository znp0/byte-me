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
    ("orders", "GET", "/api/orders"),
    ("checkout", "POST", "/api/orders"),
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


def result_row(api, spec, config, result):
    validate_result(result)
    dropped = result["dropped_iterations"]
    if type(dropped) is not int or dropped < 0:
        raise ValueError("Invalid dropped_iterations")
    target = None if api == "checkout" or not config.arrival else spec["target"]
    seconds = int(config.duration[:-1]) * {"s": 1, "m": 60, "h": 3600}[config.duration[-1]]
    planned = target * seconds if target is not None else None
    met = dropped == 0 and result["requests"] >= planned if planned is not None else None
    result = result.copy()
    passed = result.pop("thresholds_passed") and met is not False and not result.get("data_errors")
    return dict(api=api, executor=config.executor, vus=spec["vus"], target_rps=target,
                target_iterations=planned, load_met=int(met) if met is not None else None,
                cart_mode=config.cart_mode, cart_size=config.cart_size,
                checkout_mode=config.checkout_mode if api == "checkout" else "",
                duration=config.duration, passed=passed, **result)


def run_case(session, loads, config, samples, accounts_file, fixture, output, pids):
    database = fixture.database
    workload = {}
    tags = None
    routes = {api: (method, path) for api, method, path in CASES}
    for api, target in loads.items():
        method, path = routes[api]
        url = config.app_url + path
        if not config.mixed_load:
            tags = ["method:" + method, "uri:" + path.split("?")[0]]
        if api == "orders":
            url += "?" + fixture.order_query
        if method != "POST":
            auth = {"Authorization": "Bearer " + fixture.employee_token} if api == "orders" else {}
            probe = session.request(method, url.format(cartItemId=fixture.accounts[0]["itemId"]),
                                    headers=auth, json={"quantity": 2} if method == "PUT" else None, timeout=30)
            probe.raise_for_status()
        expected = {"foods": fixture.active_ids, "search": fixture.search_ids}.get(api, fixture.foods)
        if api == "orders":
            expected = fixture.page
        vus = target if api == "checkout" else (config.arrival_vus if config.arrival else target)
        workload[api] = dict(url=url, method=method, expected=expected,
                             target=None if api == "checkout" else target, vus=vus)

    name = "mixed" if config.mixed_load else next(iter(loads))
    users = sum(spec["vus"] for spec in workload.values())
    env = dict(os.environ, API=name, WORKLOAD=json.dumps(workload), EXECUTOR=config.executor,
               CART_MODE=config.cart_mode, DURATION=config.duration, ACCOUNTS_FILE=str(accounts_file))
    if name == "orders":
        env["EMPLOYEE_TOKEN_FILE"] = str(accounts_file.with_name("employee.token"))
    script = "mixed.js" if config.mixed_load else "load.js"
    command = ["k6", "run", "--quiet", str(Path(__file__).with_name(script))]
    prefix = "mixed" if config.mixed_load else f"{name}-{loads[name]}" + ("rps" if config.arrival else "")
    warmup_errors = 0
    if config.warmup != "0s":
        with (output / f"{prefix}-warmup.log").open("w") as log, \
                (output / f"{prefix}-warmup.json").open("w+") as raw, managed_process(
                    command, env=dict(env, DURATION=config.warmup), stdout=raw, stderr=log) as warm:
            if warm.wait() not in (0, 99):
                raise subprocess.CalledProcessError(warm.returncode, command)
            if "checkout" in loads:
                raw.seek(0)
                warm_result = json.load(raw)
                warm_results = warm_result if config.mixed_load else {name: warm_result}
                checkout_warm = warm_results["checkout"]
                validate_result(checkout_warm)
                warmup_errors = fixture.check_checkout(checkout_warm, workload["checkout"]["vus"],
                                                       output / f"{prefix}-warmup-correctness.json")
                fixture.restore_checkout(session)
                session.get(config.app_url + "/api/foods", timeout=30).raise_for_status()

    if name == "cart_write":
        fixture.reset(session)
    else:
        fixture.verify_data()
    # Only the telemetry collector uses the fixture admin. Never pass this token to k6.
    headers = {"Authorization": "Bearer " + fixture.admin_token}
    with ThreadPoolExecutor(max_workers=3) as pool, (output / f"{prefix}-k6.log").open("w") as log, \
            (output / f"{prefix}.json").open("w+") as raw:
        errors = []
        before = telemetry.collect(pool, config, database, headers, tags, errors)
        with managed_process(command, env=env, stdout=raw, stderr=log) as process:
            telemetry.monitor(process, samples, name, users, config, database, headers, tags, pids,
                              pool, (errors, before), sum(loads.values()) if config.arrival else None)
        # k6 returns 99 for a missed performance threshold. Keep the measurements.
        if process.returncode not in (0, 99):
            raise subprocess.CalledProcessError(process.returncode, command)
        raw.seek(0)
        result = json.load(raw)
        results = result if config.mixed_load else {name: result}
        if "checkout" in loads:
            checkout_result = results["checkout"]
            checkout_result["data_errors"] = fixture.check_checkout(
                checkout_result, workload["checkout"]["vus"], output / f"{prefix}-correctness.json")
            checkout_result["warmup_data_errors"] = warmup_errors
            checkout_result.pop("receipts", None)
            fixture.restore_checkout(session)
            session.get(config.app_url + "/api/foods", timeout=30).raise_for_status()
        if (process.returncode == 0) != all(item["thresholds_passed"] for item in results.values()):
            raise ValueError("Inconsistent k6 thresholds and exit code")
        if results.keys() != loads.keys():
            raise ValueError("Unexpected k6 scenarios")
        return [result_row(api, workload[api], config, values) for api, values in results.items()]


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
        # API probes use a customer account. k6 selects its own token per VU.
        session.headers["Authorization"] = "Bearer " + accounts[0]["token"]
        accounts_file = Path(tmp) / "accounts.json"
        accounts_file.write_text(json.dumps(accounts))
        if any("orders" in loads for loads in config.workloads):
            (Path(tmp) / "employee.token").write_text(fixture.employee_token)
        samples = csv.DictWriter(server, fieldnames=telemetry.FIELDS)
        samples.writeheader()
        errors = []
        pids = {"jvm": jvm_pid, "mysql": telemetry.attempt(errors, "mysql_pid", telemetry.mysql_pid,
                                                          config.sample_timeout_s, config.mysql_port)}
        if errors:
            print(*errors, file=log)
        writer = None
        for index, loads in enumerate(config.workloads):
            if index:
                time.sleep(config.cooldown_s)
            print(config.executor, loads, file=log, flush=True)
            results = run_case(session, loads, config, samples, accounts_file, fixture, output, pids)
            if "orders" in loads:
                fixture.verify_data()
            if "cart_write" in loads:
                fixture.reset(session)
            for result in results:
                if writer is None:
                    fieldnames = list(dict.fromkeys(k for row in results for k in row))
                    writer = csv.DictWriter(summary, fieldnames=fieldnames)
                    writer.writeheader()
                writer.writerow({key: json.dumps(value, sort_keys=True) if isinstance(value, dict) else value
                                 for key, value in result.items()})
                print(result, flush=True)
        return fixture.reference

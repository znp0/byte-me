"""Run a verified ByteMe dataset in a disposable local MySQL schema."""
import argparse
import csv
from contextlib import contextmanager
from dataclasses import asdict, dataclass, field, replace
import hashlib
from statistics import median
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
from tempfile import TemporaryDirectory
import time
import traceback
from urllib.parse import urlsplit

import requests

import benchmark
import manifest
from mysql_client import command as mysql_command


ALLOWED_APP_ENV = {
    "AUTH_BCRYPT_BULKHEAD_ENABLED", "AUTH_BCRYPT_BULKHEAD_MAX_CONCURRENT",
    "AUTH_BCRYPT_BULKHEAD_MAX_WAITING", "AUTH_BCRYPT_BULKHEAD_ACQUIRE_TIMEOUT_MS",
    "AUTH_BCRYPT_BULKHEAD_RETRY_AFTER_SECONDS",
    "ORDER_CHECKOUT_ADMISSION_ENABLED", "ORDER_CHECKOUT_MAX_CONCURRENT", "ORDER_CHECKOUT_MAX_WAITING",
    "ORDER_CHECKOUT_ACQUIRE_TIMEOUT_MS", "ORDER_CHECKOUT_RETRY_AFTER_SECONDS", "ORDER_CHECKOUT_TX_TIMEOUT_SECONDS",
    "DB_POOL_CONNECTION_TIMEOUT_MS", "DB_JDBC_CONNECT_TIMEOUT_MS", "DB_JDBC_SOCKET_TIMEOUT_MS", "DB_QUERY_TIMEOUT_MS",
}


@dataclass(frozen=True)
class Config:
    apis: tuple = ("foods", "search", "cart", "login", "cart_write")
    levels: tuple = (50, 200, 500)
    executor: str = "constant-vus"
    arrival_vus: int = 50
    mixed_load: dict = field(default_factory=dict)
    app_env: dict = field(default_factory=dict)
    cart_mode: str = "independent"
    cart_size: int = 3
    menu_extra: int = 0
    order_count: int = 0
    order_statuses: tuple = ("PENDING", "CONFIRMED", "PROCESSING", "SHIPPING", "COMPLETED", "CANCELLED")
    order_page: int = 0
    order_size: int = 20
    order_status: str = ""
    order_type: str = ""
    checkout_mode: str = "same"
    duration: str = "60s"
    warmup: str = "10s"
    runs: int = 3
    cooldown_s: int = 10
    app_url: str = "http://127.0.0.1:8080"
    metrics_url: str = "http://127.0.0.1:9090"
    sample_interval_s: int = 5
    sample_timeout_s: float = 1.0
    collect_checkout_queue: bool = False
    mysql_port: int = 3306
    jvm: tuple = ("-Xms2g", "-Xmx6g")
    hikari_maximum_pool_size: int = 50
    tomcat_max_threads: int = 200

    @property
    def arrival(self):
        return self.executor == "constant-arrival-rate"

    @property
    def account_count(self):
        if self.mixed_load:
            if not self.arrival:
                return sum(self.mixed_load.values())
            return sum(value if api == "checkout" else self.arrival_vus for api, value in self.mixed_load.items())
        return self.arrival_vus if self.arrival else max(self.levels)

    @property
    def workloads(self):
        if self.mixed_load:
            return [self.mixed_load]
        return [{api: level} for api in self.apis for level in self.levels]

    def __post_init__(self):
        if type(self.collect_checkout_queue) is not bool:
            raise ValueError("collect_checkout_queue must be boolean")
        for key in ("apis", "levels", "jvm"):
            values = getattr(self, key)
            if not isinstance(values, (tuple, list)) or not values or len(set(values)) != len(values):
                raise ValueError(f"Expected distinct values in {key}")
            object.__setattr__(self, key, tuple(values))
        if not set(self.apis) <= {case[0] for case in benchmark.CASES}:
            raise ValueError(f"Unknown API in {self.apis}")
        for n in (*self.levels, self.runs, self.mysql_port, self.hikari_maximum_pool_size, self.tomcat_max_threads):
            if type(n) is not int or n < 1:
                raise ValueError("VU levels, runs and pool sizes must be positive integers")
        for value in (self.menu_extra, self.order_count, self.order_page):
            if type(value) is not int or value < 0:
                raise ValueError("menu_extra, order_count and order_page must be non-negative integers")
        if (type(self.order_size) is not int or not 1 <= self.order_size <= 100
                or self.order_page * self.order_size > 2147483647):
            raise ValueError("Invalid order page or size")
        statuses = ("PENDING", "CONFIRMED", "PROCESSING", "SHIPPING", "COMPLETED", "CANCELLED")
        if (not isinstance(self.order_statuses, (tuple, list)) or not self.order_statuses
                or any(status not in statuses for status in self.order_statuses)):
            raise ValueError("Invalid order_statuses cycle")
        object.__setattr__(self, "order_statuses", tuple(self.order_statuses))
        if self.order_status not in ("", *statuses) or self.order_type not in ("", "DINE_IN", "DELIVERY"):
            raise ValueError("Invalid order filters")
        if self.checkout_mode not in ("same", "distinct"):
            raise ValueError("Invalid checkout_mode")
        if "checkout" in self.apis and (self.apis != ("checkout",) or self.mixed_load or self.arrival):
            raise ValueError("Checkout requires its own VU run with one purchase per customer")
        if "checkout" in self.apis and self.executor == "constant-vus":
            object.__setattr__(self, "executor", "per-vu-iterations")
        executors = ("per-vu-iterations",) if "checkout" in self.apis else ("constant-vus", "constant-arrival-rate")
        if self.executor not in executors:
            raise ValueError("Unsupported executor")
        if type(self.arrival_vus) is not int or self.arrival_vus < 1:
            raise ValueError("arrival_vus must be a positive integer")
        if self.cart_mode not in ("shared", "independent"):
            raise ValueError("Unsupported cart_mode")
        if self.mixed_load != {}:
            if (not isinstance(self.mixed_load, dict) or len(self.mixed_load) < 2
                    or not self.mixed_load.keys() <= {"login", "foods", "cart", "checkout"}
                    or any(type(n) is not int or n < 1 for n in self.mixed_load.values())):
                raise ValueError("mixed_load needs positive loads for at least two of login, foods, cart, checkout")
            object.__setattr__(self, "mixed_load", dict(sorted(self.mixed_load.items())))
        if not isinstance(self.app_env, dict):
            raise ValueError("app_env must be a mapping")
        normalized_env = {}
        for key, value in self.app_env.items():
            if key not in ALLOWED_APP_ENV or not isinstance(value, str):
                raise ValueError(f"Unsupported app_env entry: {key!r}")
            normalized_env[key] = value
        object.__setattr__(self, "app_env", dict(sorted(normalized_env.items())))
        if type(self.cooldown_s) is not int or self.cooldown_s < 1:
            raise ValueError("cooldown_s must be a positive integer")
        if type(self.cart_size) is not int or not 1 <= self.cart_size <= 50:
            raise ValueError("cart_size must be between 1 and 50")
        if type(self.sample_interval_s) is not int or self.sample_interval_s < 1:
            raise ValueError("sample_interval_s must be a positive integer")
        if type(self.sample_timeout_s) not in (int, float) or not 0 < self.sample_timeout_s <= self.sample_interval_s:
            raise ValueError("sample_timeout_s must be positive and no larger than sample_interval_s")
        if self.mysql_port > 65535:
            raise ValueError("Invalid MySQL port")
        if not re.fullmatch(r"[1-9]\d*[smh]", self.duration):
            raise ValueError("Use a positive duration like 30s or 1m")
        if self.warmup != "0s" and not re.fullmatch(r"[1-9]\d*[smh]", self.warmup):
            raise ValueError("Use a positive warm-up duration or 0s to disable it")
        for url in (self.app_url, self.metrics_url):
            if not re.fullmatch(r"http://127\.0\.0\.1:[1-9]\d{0,4}", url) or not urlsplit(url).port:
                raise ValueError("Use http://127.0.0.1:<port>")
        for arg in self.jvm:
            if not re.fullmatch(r"-Xm[sx][1-9]\d*[kKmMgG]|-XX:ActiveProcessorCount=[1-9]\d*", arg):
                raise ValueError(f"Unsupported JVM option: {arg}")


def new_output(root, revision, config):
    digest = hashlib.sha256(json.dumps(asdict(config), sort_keys=True).encode()).hexdigest()[:16]
    output = Path(root) / revision / digest / secrets.token_hex(8)
    output.mkdir(parents=True, exist_ok=False)
    return output


@contextmanager
def database(dataset, log, port=3306):
    # Only create/drop the randomly named schema and account owned by this run.
    name = "bm" + secrets.token_hex(12)
    password = secrets.token_hex(20)

    def sql(statement):
        subprocess.run(mysql_command(port=port), input=statement, text=True, check=True, stderr=log)

    actual_port = subprocess.check_output(mysql_command("-NB", "-e", "SELECT @@port", port=port),
                                          text=True, stderr=log).strip()
    if int(actual_port) != port:
        raise ValueError("MySQL client and JDBC must use the same server port")
    sql(f"CREATE DATABASE {name} CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_ci;")
    try:
        sql(f"CREATE USER '{name}'@'%' IDENTIFIED BY '{password}';")
        try:
            sql(f"GRANT ALL ON {name}.* TO '{name}'@'%';")
            if (dataset / "schema.sql").exists():
                load_sql(dataset / "schema.sql", name, log, port)
                load_sql(dataset / "seed.sql", name, log, port)
            yield name, password
        finally:
            sql(f"DROP USER '{name}'@'%';")
    finally:
        sql(f"DROP DATABASE {name};")


def load_sql(path, name, log, port=3306):
    with path.open("rb") as source:
        subprocess.run(mysql_command(name, port=port), stdin=source, check=True, stderr=log)


def wait_ready(process, config):
    deadline = time.monotonic() + 600
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("JVM exited during startup. Check server.log")
        try:
            response = requests.get(config.metrics_url + "/actuator/health", timeout=2)
            if response.ok and response.json().get("status") == "UP":
                return
        except requests.RequestException:
            pass
        time.sleep(1)
    raise TimeoutError("Backend health check timed out")


def run_once(dataset, output, config, log, reference):
    # Never mistake an existing service on one of our ports for this run.
    for url in {config.app_url, config.metrics_url}:
        with socket.socket() as probe:
            if probe.connect_ex(("127.0.0.1", urlsplit(url).port)) == 0:
                raise RuntimeError(f"Port already in use: {url}")
    with TemporaryDirectory() as tmp, database(dataset, log, config.mysql_port) as (name, password):
        private, public = Path(tmp) / "private.pem", Path(tmp) / "public.pem"
        subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-out", private,
                        "-pkeyopt", "rsa_keygen_bits:2048"], check=True, stderr=log)
        subprocess.run(["openssl", "pkey", "-in", private, "-pubout", "-out", public],
                       check=True, stderr=log)
        env = dict(os.environ,
                   DB_URL=f"jdbc:mysql://127.0.0.1:{config.mysql_port}/{name}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
                   DB_USERNAME=name, DB_PASSWORD=password,
                   SERVER_PORT=str(urlsplit(config.app_url).port), SERVER_ADDRESS="127.0.0.1",
                   MANAGEMENT_SERVER_PORT=str(urlsplit(config.metrics_url).port),
                   MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE="health,metrics",
                   AUTH_JWT_PRIVATE_KEY_FILE=str(private), AUTH_JWT_PUBLIC_KEY_FILE=str(public),
                   AUTH_LOGIN_EMAIL_LIMIT="1000000", AUTH_LOGIN_IP_LIMIT="1000000",
                   AUTH_LOGIN_WINDOW_SECONDS="900",
                   SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=str(config.hikari_maximum_pool_size),
                   SERVER_TOMCAT_THREADS_MAX=str(config.tomcat_max_threads))
        if config.metrics_url != config.app_url:
            env["MANAGEMENT_SERVER_ADDRESS"] = "127.0.0.1"
        env.update(config.app_env)
        command = ["java", *config.jvm, "-jar", dataset / "application.jar"]
        with (output / "server.log").open("w") as server, benchmark.managed_process(
                command, env=env, stdout=server, stderr=subprocess.STDOUT) as process:
            wait_ready(process, config)
            if not (dataset / "schema.sql").exists():
                load_sql(dataset / "seed.sql", name, log, config.mysql_port)
            return benchmark.run(output, config, name, log, reference, process.pid)


def aggregate(outputs, config):
    """Combine only this invocation's complete, comparable repetitions."""
    if config.runs < 3 or config.warmup == "0s":
        print("Smoke test only. Aggregation requires warm-up and at least three runs.")
        return None
    if len(outputs) != config.runs or len(set(outputs)) != config.runs:
        raise ValueError("Expected one distinct output per repetition")
    first = json.loads((outputs[0] / "manifest.json").read_text())
    load_column = "target_rps" if config.arrival else "vus"
    groups = {pair: [] for workload in config.workloads for pair in workload.items()}
    rows = []
    for index, output in enumerate(outputs, 1):
        if (output / "status.txt").read_text().strip() != "completed":
            raise ValueError(f"Incomplete run: {output}")
        report = json.loads((output / "manifest.json").read_text())
        if report["revision"] != first["revision"] or report["run_id"] != output.name:
            raise ValueError(f"Unexpected revision or run ID: {output}")
        changes = list(manifest.differences(first, report))
        if changes:
            raise ValueError(f"Incompatible run {output}: {changes}")
        seen = set()
        with (output / "summary.csv").open() as summary:
            for row in csv.DictReader(summary):
                key = row["api"], int(row[load_column] or row["vus"])
                if key not in groups or key in seen or row["duration"] != config.duration:
                    raise ValueError(f"Unexpected or duplicate measurement {key} in {output}")
                seen.add(key)
                groups[key].append(row)
                rows.append(dict(run=index, run_id=output.name, **row))
        if seen != groups.keys():
            raise ValueError(f"Missing measurements in {output}: {groups.keys() - seen}")

    folder = outputs[0].parent / ("aggregate-" + outputs[0].name)
    folder.mkdir()
    with (folder / "runs.csv").open("w") as stream:
        writer = csv.DictWriter(stream, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    with (folder / "aggregate.csv").open("w") as stream:
        writer = csv.writer(stream)
        writer.writerow(["api", load_column, "runs", "passed_runs", "metric", "samples", "median", "min", "max"])
        for (api, level), group in groups.items():
            passed = sum(row["passed"] == "True" for row in group)
            for metric in group[0]:
                if metric in {"api", "vus", "target_rps", "executor", "cart_mode", "cart_size",
                              "checkout_mode", "warmup_data_errors", "duration", "passed", "status_counts", "error_code_counts"}:
                    continue
                values = [float(row[metric]) for row in group if row[metric] != ""]
                stats = (median(values), min(values), max(values)) if values else (None, None, None)
                writer.writerow([api, level, len(group), passed, metric, len(values), *stats])
    print(f"Aggregate -> {folder}", flush=True)
    return folder


def run(root, config):
    dataset = Path(__file__).resolve().parent
    subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=dataset, check=True)
    revision, hashes = manifest.inputs(dataset)
    outputs = []
    reference = None
    for i in range(config.runs):
        if i:
            time.sleep(config.cooldown_s)
        output = new_output(root, revision, config)
        print(f"Run {i+1}/{config.runs} -> {output}", flush=True)
        with (output / "runner.log").open("w", buffering=1) as log:
            try:
                for f in ("SHA256SUMS", "revision.txt"):
                    shutil.copy(dataset / f, output)
                (output / "config.json").write_text(json.dumps(asdict(config), indent=2) + "\n")
                manifest.write_manifest(output, revision, hashes, asdict(config))
                reference = run_once(dataset, output, config, log, reference)
                if not reference:
                    raise ValueError("Missing verified fixture")
                metadata = output / "manifest.json"
                report = json.loads(metadata.read_text())
                report["fixture"] = reference
                metadata.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
            except BaseException:
                traceback.print_exc(file=log)
                (output / "status.txt").write_text("failed\n")
                raise
            (output / "status.txt").write_text("completed\n")
        outputs.append(output)
    aggregate(outputs, config)
    return outputs


def cart_matrix(config):
    """One independent dataset setup and report per cart size and contention mode."""
    executor = "constant-arrival-rate" if config.arrival else "constant-vus"
    return [replace(config, apis=("cart_write",), executor=executor, mixed_load={}, cart_mode=mode, cart_size=size)
            for size in (1, 10, 50) for mode in ("shared", "independent")]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, help="JSON file with Config fields")
    parser.add_argument("--output", type=Path, default=Path("/kaggle/working"))
    parser.add_argument("--cart-matrix", action="store_true", help="Run all six cart write configurations")
    args = parser.parse_args()
    config = Config(**json.loads(args.config.read_text())) if args.config else Config()
    for index, case in enumerate(cart_matrix(config) if args.cart_matrix else [config]):
        if index:
            time.sleep(config.cooldown_s)
        run(args.output, case)

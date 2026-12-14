"""Linux process and server measurements, independent of k6 request results."""
import math
import os
from pathlib import Path
import subprocess
import time

import requests


FIELDS = [
    "api", "vus", "target_rps", "timestamp", "interval_s", "phase", "late_s", "missed_intervals", "collection_s",
    "jvm_pid", "jvm_cpu_pct", "jvm_rss_bytes", "mysql_pid", "mysql_cpu_pct", "mysql_rss_bytes",
    "k6_pid", "k6_cpu_pct", "k6_rss_bytes", "hikari_pending", "http_interval_s", "server_rps",
    "server_avg_ms", "sql_interval_s", "sql_count", "sql_avg_ms", "errors",
]
SQL = """
SELECT SUM(COUNT_STAR), SUM(SUM_TIMER_WAIT)
FROM performance_schema.events_statements_summary_by_digest
WHERE SCHEMA_NAME = DATABASE()
  AND DIGEST_TEXT REGEXP '^(SELECT|INSERT|UPDATE|DELETE) '
"""
TICKS = os.sysconf("SC_CLK_TCK")
PAGE_SIZE = os.sysconf("SC_PAGE_SIZE")


def mysql_pid(timeout):
    # MySQL may run inside a different PID namespace during local Docker tests.
    pid = os.getenv("BENCHMARK_MYSQL_PID")
    if not pid:
        path = subprocess.check_output(["mysql", "-NB", "-e", "SELECT @@pid_file"],
                                       text=True, timeout=timeout, stderr=subprocess.PIPE).strip()
        pid = Path(path).read_text().strip()
    pid = int(pid)
    if Path(f"/proc/{pid}/comm").read_text().strip() != "mysqld":
        raise ValueError("MySQL PID does not point to mysqld")
    return pid


def process_stats(pid):
    # stat fields 14/15, 22 and 24. The command in parentheses can contain spaces.
    fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
    if fields[0] in ("X", "Z"):
        raise ProcessLookupError(pid)
    return int(fields[19]), int(fields[11]) + int(fields[12]), int(fields[21]) * PAGE_SIZE


def sql_counters(database, timeout):
    output = subprocess.check_output(["mysql", database, "-N", "-B", "-e", SQL],
                                     text=True, stderr=subprocess.PIPE, timeout=timeout)
    count, elapsed = map(int, output.split())
    return count, elapsed / 1e9  # Performance Schema uses picoseconds.


def metric(url, headers, timeout, name, tags=()):
    response = requests.get(url + "/actuator/metrics/" + name, headers=headers,
                            params=[("tag", tag) for tag in tags], timeout=timeout,
                            allow_redirects=False)
    response.raise_for_status()
    values = {m["statistic"]: m["value"] for m in response.json()["measurements"]}
    if name == "hikaricp.connections.pending":
        return values["VALUE"]
    return values["COUNT"], values["TOTAL_TIME"] * 1000


def attempt(errors, source, fn, *args):
    try:
        return fn(*args)
    except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError, IndexError) as exc:
        # Never include URLs, credentials or response bodies in CSV.
        reason = type(exc).__name__
        if isinstance(exc, requests.HTTPError) and exc.response is not None:
            reason = f"HTTP_{exc.response.status_code}"
        errors.append(f"{source}:{reason}")
        return None


def timed(fn, *args):
    value = fn(*args)
    if not all(math.isfinite(v) and v >= 0 for v in (value if isinstance(value, tuple) else (value,))):
        raise ValueError("Invalid measurement")
    return time.monotonic(), value


def counter_delta(row, source, previous, current, errors):
    if current is None or previous is None:
        if previous is None and current is not None:
            errors.append(f"{source}:no_baseline")
        return
    seconds = current[0] - previous[0]
    count = current[1][0] - previous[1][0]
    elapsed = current[1][1] - previous[1][1]
    if seconds <= 0 or count < 0 or elapsed < 0:
        errors.append(f"{source}:counter_reset")
        return
    row[source + "_interval_s"] = seconds
    if source == "http":
        row["server_rps"] = count / seconds
        row["server_avg_ms"] = elapsed / count if count else None
    else:
        row["sql_count"] = count
        row["sql_avg_ms"] = elapsed / count if count else None


def collect(pool, config, database, headers, tags, errors):
    timeout = config.sample_timeout_s
    args = (config.metrics_url, headers, timeout)
    jobs = {
        "hikari": pool.submit(timed, metric, *args, "hikaricp.connections.pending"),
        "sql": pool.submit(timed, sql_counters, database, timeout),
    }
    # A mixed run has no single route. Avoid including management traffic in its RPS.
    if tags is not None:
        jobs["http"] = pool.submit(timed, metric, *args, "http.server.requests", tags)
    return {key: attempt(errors, key, job.result) for key, job in jobs.items()}


def sample_processes(row, pids, previous, seconds, errors):
    for name, pid in pids.items():
        row[name + "_pid"] = pid
        if pid is None:
            errors.append(f"{name}:pid_unavailable")
            continue
        current = attempt(errors, name, process_stats, pid)
        last = previous.get(name)
        if current is None:
            if last is not None:
                previous[name] = (last[0], None, None)
            continue
        if last is not None and last[0] != current[0]:
            errors.append(f"{name}:pid_changed")
            continue
        previous[name] = current
        row[name + "_rss_bytes"] = current[2]
        if last is None or last[1] is None:
            if seconds is not None:
                errors.append(f"{name}:no_baseline")
        elif last[1] > current[1]:
            errors.append(f"{name}:counter_reset")
        elif seconds > 0:
            row[name + "_cpu_pct"] = 100 * (current[1] - last[1]) / TICKS / seconds


def monitor(process, writer, api, users, config, database, headers, tags, pids, pool, baseline, target_rps=None):
    """Sample on monotonic deadlines. Skip missed ticks instead of issuing catch-up bursts."""
    period = config.sample_interval_s
    previous = {}
    pids = dict(pids, k6=process.pid)
    start = time.monotonic()
    row = dict(api=api, vus=users, target_rps=target_rps, timestamp=time.time(), phase="start")
    errors, before = baseline
    sample_processes(row, pids, previous, None, errors)
    if before["hikari"] is not None:
        row["hikari_pending"] = before["hikari"][1]
    writer.writerow(dict(row, errors=";".join(errors)))
    deadline = start + period
    while True:
        try:
            process.wait(timeout=max(0, deadline - time.monotonic()))
            ended = True
        except subprocess.TimeoutExpired:
            ended = False
        now = time.monotonic()
        seconds = now - start
        late = max(0, now - deadline)
        missed = int(late // period)
        row = dict(api=api, vus=users, target_rps=target_rps, timestamp=time.time(), interval_s=seconds,
                   phase="end" if ended else "sample", late_s=late, missed_intervals=missed)
        errors = []
        if ended:
            # wait() has reaped k6. Do not attribute memory or CPU from a recycled PID.
            pids.pop("k6")
        sample_processes(row, pids, previous, seconds, errors)
        after = collect(pool, config, database, headers, tags, errors)
        if after["hikari"] is not None:
            row["hikari_pending"] = after["hikari"][1]
        for source in ("sql", "http"):
            if source not in after:
                continue
            counter_delta(row, source, before[source], after[source], errors)
        row["collection_s"] = time.monotonic() - now
        row["errors"] = ";".join(errors)
        writer.writerow(row)
        if ended:
            return
        start, before = now, after
        deadline += (missed + 1) * period

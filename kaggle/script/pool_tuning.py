"""P1.11: tune Hikari first, then Tomcat, using one fixed mixed workload."""
import argparse
import csv
from dataclasses import asdict, replace
import json
import math
from pathlib import Path
import re
import shutil
from statistics import mean, median
import subprocess
import sys
import time


POOLS = (50, 4, 8, 12, 16)
THREADS = (200, 32, 64, 100)
CASE = "mixed-login-60"
LIMITS = dict(min_rps_ratio=.95, max_latency_ratio=1.10, max_cpu_cost_ratio=1.10,
              max_extra_pending=1, min_gain=.05, min_coverage=.8)
RPS = "successful_rps"
LATENCIES = ("successful_p95_ms", "successful_p99_ms")
CPU = ("jvm_cpu_pct", "mysql_cpu_pct", "k6_cpu_pct")
COUNTS = ("successful_requests", "rejected_requests", "error_requests", "dropped_iterations")


def save(path, data):
    path.write_text(json.dumps(data, indent=2, allow_nan=False) + "\n")


def rows(path):
    with path.open() as stream:
        return list(csv.DictReader(stream))


def number(row, key):
    value = float(row[key])
    if not math.isfinite(value) or value < 0:
        raise ValueError(f"Invalid {key}")
    return value


def measure(path, config):
    summary = rows(path / "summary.csv")
    if sorted(r["api"] for r in summary) != sorted(config.mixed_load):
        raise ValueError(f"Unexpected APIs in {path}")
    apis = {}
    for row in summary:
        api = row["api"]
        if int(row["target_rps"]) != config.mixed_load[api] or row["duration"] != config.duration:
            raise ValueError(f"Unexpected workload in {path}")
        data = {key: number(row, key) for key in (RPS, *COUNTS, "load_met")}
        if data["successful_requests"] == 0:
            if data[RPS] != 0 or any(row[key] != "" for key in LATENCIES):
                raise ValueError(f"Inconsistent zero-success result for {api} in {path}")
            data.update(dict.fromkeys(LATENCIES))
        else:
            data.update({key: number(row, key) for key in LATENCIES})
            if not all(data[key] > 0 for key in (RPS, *LATENCIES)):
                raise ValueError(f"Invalid successful samples for {api} in {path}")
        apis[api] = data

    samples = [r for r in rows(path / "server.csv") if r["phase"] == "sample"]
    # k6 is already reaped at the end. Use only intervals with live processes.
    stats = dict(samples=len(samples), missed=sum(int(r["missed_intervals"]) for r in samples),
                 late=max((number(r, "late_s") for r in samples), default=None),
                 collection_errors=sum(bool(r["errors"]) for r in samples))
    for key in (*CPU, "hikari_pending"):
        values = [number(r, key) for r in samples if r[key]]
        stats["missing_" + key] = len(samples) - len(values)
        stats[key] = (max(values) if key == "hikari_pending" else mean(values)) if values else None
    seconds = int(config.duration[:-1]) * {"s": 1, "m": 60, "h": 3600}[config.duration[-1]]
    expected = max(len(samples) + stats["missed"], seconds // config.sample_interval_s, 1)
    if any(len(samples) - stats["missing_" + k] < expected * LIMITS["min_coverage"]
           for k in (*CPU, "hikari_pending")):
        raise ValueError(f"Missing CPU or Hikari pending in {path}")
    successful_rps = sum(a[RPS] for a in apis.values())
    stats["cpu_cost"] = (stats[CPU[0]] + stats[CPU[1]]) / successful_rps if successful_rps else None
    return apis, stats


def complete_median(values):
    values = list(values)
    # A failed repetition must not disappear from the aggregate.
    return median(values) if all(v is not None for v in values) else None


def summarize(paths, config):
    runs = [measure(p, config) for p in paths]
    result = {}
    for api in config.mixed_load:
        result[api] = {key: (sum if key in COUNTS or key == "load_met" else complete_median)(
            data[api][key] for data, _ in runs) for key in runs[0][0][api]}
    resources = {key: complete_median(stats[key] for _, stats in runs)
                 for key in (*CPU, "hikari_pending", "cpu_cost")}
    return dict(apis=result, resources=resources, telemetry=[stats for _, stats in runs],
                runs=[p.name for p in paths])


def missing_successes(result):
    return [api for api, data in result["apis"].items()
            if data[RPS] == 0 or any(data[key] is None for key in LATENCIES)]


def compare(base, candidate):
    unavailable = [f"baseline {api}: no successful samples in at least one run"
                   for api in missing_successes(base)]
    unavailable += [f"{api}: no successful samples in at least one run"
                    for api in missing_successes(candidate)]
    if unavailable:
        return dict(score=None, reasons=unavailable)
    reasons = []
    ratios = []
    for api, ref in base["apis"].items():
        new = candidate["apis"][api]
        rate = new[RPS] / ref[RPS]
        latency = [new[k] / ref[k] for k in LATENCIES]
        ratios.append(rate / math.sqrt(math.prod(latency)))
        if rate < LIMITS["min_rps_ratio"]:
            reasons.append(f"{api}: RPS")
        if max(latency) > LIMITS["max_latency_ratio"]:
            reasons.append(f"{api}: latency")
        for key in ("error_requests", "rejected_requests", "dropped_iterations"):
            if new[key] > ref[key]:
                reasons.append(f"{api}: {key}")
        if new["load_met"] < ref["load_met"]:
            reasons.append(f"{api}: load_met")
    ref, new = base["resources"], candidate["resources"]
    if new["cpu_cost"] > ref["cpu_cost"] * LIMITS["max_cpu_cost_ratio"]:
        reasons.append("server CPU per success")
    if new["hikari_pending"] > ref["hikari_pending"] + LIMITS["max_extra_pending"]:
        reasons.append("Hikari pending")
    score = math.prod(ratios) ** (1 / len(ratios))
    if score < 1 + LIMITS["min_gain"]:
        reasons.append("insufficient gain")
    return dict(score=score, reasons=reasons)


def select(results, baseline):
    decisions = {key: compare(results[baseline], data) for key, data in results.items() if key != baseline}
    eligible = [key for key, info in decisions.items() if not info["reasons"]]
    winner = (None if missing_successes(results[baseline]) else
              max(eligible, key=lambda key: decisions[key]["score"], default=baseline))
    return dict(baseline=baseline, selected=winner, comparisons=decisions)


def verify_revision(runner, dataset, expected_revision):
    if not re.fullmatch(r"[0-9a-f]{40}", expected_revision):
        raise ValueError("Expected a full Git commit for --revision")
    revision, _ = runner.manifest.inputs(dataset)
    if revision != expected_revision:
        raise ValueError(f"Stale dataset: expected {expected_revision}, found {revision}")
    return revision


def workload(runner, protocol):
    case = next(c for c in protocol["groups"]["auth"] if c["name"] == CASE)
    config = runner.Config(**{**protocol["common"], **case["config"]})
    if (config.hikari_maximum_pool_size != POOLS[0] or config.tomcat_max_threads != THREADS[0]
            or not config.arrival or config.mixed_load != {"foods": 300, "cart": 200, "login": 60}
            or config.arrival_vus != 100):
        raise ValueError("Expected the original mixed baseline with warm-up and >=3 runs")
    return config


def experiment(output, runner, base, expected_revision=None):
    if base.runs < 3 or base.warmup == "0s":
        raise ValueError("Selection requires at least three runs after warm-up")
    output.mkdir(parents=True, exist_ok=False)
    shutil.copy(__file__, output)
    save(output / "plan.json", dict(case=CASE, revision=expected_revision, config=asdict(base), pools=POOLS,
                                    threads=THREADS, limits=LIMITS))
    base_config = json.loads(json.dumps(asdict(base)))
    reference = None
    results = {}

    def evaluate(pool, threads):
        nonlocal reference
        config = replace(base, hikari_maximum_pool_size=pool, tomcat_max_threads=threads)
        name = f"hikari-{pool}-tomcat-{threads}"
        print(name, flush=True)
        if reference:
            time.sleep(config.cooldown_s)
        paths = runner.run(output / "raw" / name, config)
        if len(set(paths)) != config.runs:
            raise ValueError(f"Incomplete repetitions for {name}")
        for path in paths:
            report = json.loads((path / "manifest.json").read_text())
            if expected_revision is not None and report["revision"] != expected_revision:
                raise ValueError(f"Unexpected build revision in {path}")
            if report["config"] != json.loads(json.dumps(asdict(config))):
                raise ValueError(f"Unexpected configuration in {path}")
            # The runner verifies repetitions. Compare across groups too, after
            # checking the two expected knobs against the exact planned values.
            report["config"] = base_config
            if reference is None:
                reference = report
            changes = list(runner.manifest.differences(reference, report))
            if reference["revision"] != report["revision"] or changes:
                raise ValueError(f"Incompatible build or environment in {path}: {changes}")
        results[name] = summarize(paths, config)
        save(output / "results.json", results)
        return results[name]

    pools = {pool: evaluate(pool, THREADS[0]) for pool in POOLS}
    hikari = select(pools, POOLS[0])
    save(output / "hikari.json", hikari)
    # Keep collecting the Tomcat stage even if the pool control is unusable.
    # Neither stage can establish a recommendation without a valid control.
    pool = hikari["selected"] if hikari["selected"] is not None else POOLS[0]
    threads = {THREADS[0]: pools[pool]}
    for count in THREADS[1:]:
        threads[count] = evaluate(pool, count)
    tomcat = select(threads, THREADS[0])
    selected = None
    if hikari["selected"] is not None and tomcat["selected"] is not None:
        selected = replace(base, hikari_maximum_pool_size=pool, tomcat_max_threads=tomcat["selected"])
    selection = dict(hikari=hikari, tomcat=tomcat,
                     all_targets_met=selected is not None and all(
                         a["load_met"] == base.runs for a in threads[tomcat["selected"]]["apis"].values()))
    if selected is not None:
        save(output / "selected-config.json", asdict(selected))
    save(output / "selection.json", selection)
    print(json.dumps(selection, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dataset", type=Path, required=True)
    parser.add_argument("--revision", required=True, help="Full Git commit of the intended application build")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--protocol", type=Path, default=Path(__file__).parent / "configs/baseline-20261215.json")
    args = parser.parse_args()
    dataset = args.dataset.resolve()
    subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=dataset, check=True)
    sys.path.insert(0, str(dataset))
    import runner
    if Path(runner.__file__).resolve().parent != dataset:
        parser.error("Missing dataset runner")
    revision = verify_revision(runner, dataset, args.revision)
    experiment(args.output.resolve(), runner, workload(runner, json.loads(args.protocol.read_text())), revision)

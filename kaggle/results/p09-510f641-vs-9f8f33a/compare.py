"""Verify the archived Kaggle measurements and regenerate the paired CSV files."""
import argparse
from collections import Counter, defaultdict
import csv
from io import StringIO
import json
from pathlib import Path
from statistics import median
import sys
from zipfile import ZipFile

from paired import BASE, PROFILES, REVISIONS

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT.parents[1] / "script"))
from manifest import differences
from benchmark import validate_result
from runner import Config


def require(condition, message):
    if not condition:
        raise ValueError(message)


def write(folder, name, rows):
    with (folder / name).open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def main(local=False):
    folder = ROOT / "local" if local else ROOT
    hashes = {name: sha for sha, name in (line.split() for line in (ROOT / "hashes.txt").read_text().splitlines())}
    all_runs, samples, comparisons = [], [], []
    with ZipFile(folder / "raw.zip") as archive:
        def read(name):
            return archive.read(name).decode()

        def table(name):
            return list(csv.DictReader(StringIO(read(name))))

        for job, profiles in PROFILES.items():
            require(read(job + "/completed.txt").strip() == "completed", job)
            for stage, n in [("smoke", 1), ("formal", 3)]:
                for profile, settings in profiles.items():
                    prefix = f"{job}/{stage}/{profile}/"
                    config = Config(**json.loads(read(prefix + "settings.json")))
                    require(config.runs == n, prefix)
                    params = dict(BASE, **settings)
                    if local:
                        params.update(mysql_port=32769, app_url="http://127.0.0.1:18931",
                                      metrics_url="http://127.0.0.1:18932")
                    if stage == "smoke":
                        params.update(runs=1, levels=[2], duration="3s", warmup="2s", cooldown_s=1)
                        if "mixed_load" in params:
                            params.update(arrival_vus=3, mixed_load={api: 2 for api in params["mixed_load"]})
                    require(config == Config(**params), prefix)
                    first = None
                    grouped = defaultdict(list)
                    for rev in REVISIONS:
                        paths = sorted(p[:-13] for p in archive.namelist()
                                       if p.startswith(prefix + rev) and p.endswith("manifest.json"))
                        require(len(paths) == n, (prefix, rev, len(paths)))
                        for path in paths:
                            m = json.loads(read(path + "manifest.json"))
                            require(m["revision"].startswith(rev) and m["run_id"] == path.split("/")[-2], path)
                            require(Config(**m["config"]) == config and m.get("fixture"), path)
                            require(read(path + "status.txt").strip() == "completed", path)
                            first = first or m
                            changes = list(differences(first, m))
                            require(not changes, (path, changes))
                            for name, sha in m["sha256"].items():
                                key = {"application.jar": f"application-{rev}.jar",
                                       "revision.txt": f"revision-{rev}.txt"}.get(name, name)
                                require(hashes[key] == sha, path + name)
                            rows = table(path + "summary.csv")
                            expected = Counter(pair for loads in config.workloads for pair in loads.items())
                            level = "target_rps" if config.arrival else "vus"
                            require(Counter((r["api"], int(r[level])) for r in rows) == expected, path)
                            for r in rows:
                                api = r["api"]
                                case = "mixed" if config.mixed_load else f"{api}-{r[level]}"
                                raw = json.loads(read(path + case + ".json"))
                                data = raw[api] if config.mixed_load else raw
                                validate_result(data)
                                for key, value in data.items():
                                    if key in ("thresholds_passed", "receipts"):
                                        continue
                                    require(json.loads(r[key] or "null") == value, (path, key))
                                if api == "checkout":
                                    for phase in ("", "warmup-"):
                                        audit = json.loads(read(path + case + "-" + phase + "correctness.json"))
                                        require(len(audit["errors"]) == int(r[phase.replace("-", "_") + "data_errors"]), path)
                                all_runs.append(dict(stage=stage, profile=profile, revision=rev, run_id=m["run_id"], **r))
                                grouped[api, rev].append(r)
                            telemetry = table(path + "server.csv")
                            require(telemetry, path)
                            samples.append(dict(stage=stage, profile=profile, revision=rev, run_id=m["run_id"],
                                                rows=len(telemetry), errors=sum(bool(t["errors"]) for t in telemetry),
                                                missed=sum(int(t["missed_intervals"] or 0) for t in telemetry),
                                                max_interval_s=max(float(t["interval_s"] or 0) for t in telemetry)))
                    if stage != "formal":
                        continue
                    for api, rev in grouped:
                        if rev != REVISIONS[0]:
                            continue
                        for metric in ("successful_rps", "successful_p95_ms", "p95_ms", "rps", "error_requests",
                                       "rejected_requests", "dropped_iterations", "data_errors"):
                            row = dict(profile=profile, api=api, metric=metric)
                            medians = []
                            for version in REVISIONS:
                                values = [float(r[metric]) for r in grouped[api, version] if r.get(metric)]
                                mid = median(values) if values else None
                                medians.append(mid)
                                for key, value in (("n", len(values)), ("median", mid), ("min", min(values, default=None)),
                                                   ("max", max(values, default=None))):
                                    row[f"{version}_{key}"] = value
                            if any(value is not None for value in medians):
                                a, b = medians
                                row["delta_pct"] = round(100 * (b / a - 1), 2) if a and b is not None else None
                                comparisons.append(row)
    for row in all_runs:
        for key in ("data_errors", "warmup_data_errors"):
            row.setdefault(key, "")
    write(folder, "runs.csv", all_runs)
    write(folder, "telemetry.csv", samples)
    write(folder, "comparison.csv", comparisons)
    print(f"Verified {len(samples)} runs and {len(all_runs)} measurements")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--local", action="store_true")
    main(parser.parse_args().local)

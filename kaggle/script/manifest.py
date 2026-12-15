"""Record the Kaggle benchmark inputs and compare runs before aggregation."""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import platform
import re
import subprocess

from mysql_client import command as mysql_command


def inputs(dataset):
    # The notebook runs sha256sum -c before loading this module.
    required = {"application.jar", "seed.sql", "revision.txt", "benchmark.py", "load.js", "mixed.js", "manifest.py", "runner.py", "fixtures.py", "telemetry.py", "mysql_client.py"}
    if (dataset / "schema.sql").is_file():
        required.add("schema.sql")
    hashes = {}
    for line in (dataset / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split()
        if not re.fullmatch("[0-9a-f]{64}", digest) or name in hashes:
            raise ValueError(f"Invalid checksum entry for {name}")
        hashes[name] = digest
    if hashes.keys() != required:
        raise ValueError(f"Unexpected or missing checksum entries: {sorted(required ^ hashes.keys())}")
    revision = (dataset / "revision.txt").read_text().strip()
    if not re.fullmatch("[0-9a-f]{40}", revision):
        raise ValueError("Expected a full Git commit in revision.txt")
    return revision, hashes


def read(path):
    try:
        return path.read_text().strip()
    except OSError:
        return None


def limits(root=Path("/sys/fs/cgroup"), membership=Path("/proc/self/cgroup")):
    """Use the tightest visible ancestor limit. None means unavailable, 'max' unlimited."""
    groups = {}
    for line in (read(membership) or "").splitlines():
        _, controllers, path = line.split(":", 2)
        for controller in controllers.split(","):
            groups[controller] = path.lstrip("/")

    def values(controller, v1, v2):
        legacy = controller in groups
        base = root / controller if legacy else root
        if legacy and controller == "cpu" and not base.exists():
            base = root / "cpu,cpuacct"
        sub = Path(groups.get(controller, groups.get("", "")))
        paths = [sub, *sub.parents] if ".." not in sub.parts else [Path(".")]
        for path in paths:
            folder = base / path
            value = read(folder / (v1 if legacy else v2))
            if value is None:
                continue
            if controller == "cpu":
                if legacy:
                    period = read(folder / "cpu.cfs_period_us")
                    if period is None:
                        continue
                else:
                    value, period = value.split()
                yield "max" if value in ("max", "-1") else int(value) / int(period)
            else:
                yield "max" if value == "max" or int(value) >= 2**60 else int(value)

    def tightest(entries):
        entries = list(entries)
        return min((v for v in entries if v != "max"), default="max" if entries else None)

    return {
        "cpu_quota_cores": tightest(values("cpu", "cpu.cfs_quota_us", "cpu.max")),
        "memory_limit_bytes": tightest(values("memory", "memory.limit_in_bytes", "memory.max")),
    }


def environment(mysql_port=3306):
    def command(*args):
        return subprocess.check_output(args, text=True).strip()

    java = subprocess.run(["java", "-version"], capture_output=True, text=True, check=True)
    version = next(line for line in (java.stderr + java.stdout).splitlines()
                   if line.startswith(("openjdk version", "java version")))
    cpuinfo = Path("/proc/cpuinfo").read_text().splitlines()
    model = next((line.split(":", 1)[1].strip() for line in cpuinfo if line.startswith("model name")), None)
    memory = next(line for line in Path("/proc/meminfo").read_text().splitlines() if line.startswith("MemTotal:"))
    return {
        "java": version,
        "mysql": command(*mysql_command("-N", "-B", "-e", "SELECT VERSION()", port=mysql_port)),
        "k6": command("k6", "version"),
        "python": platform.python_version(),
        "architecture": platform.machine(),
        "cpu_model": model,
        "logical_cpus": os.cpu_count(),
        "affinity_cpus": len(os.sched_getaffinity(0)),
        "ram_bytes": int(memory.split()[1]) * 1024,
        **limits(),
    }


def write_manifest(output, revision, hashes, config):
    manifest = {
        "version": 1,
        "created_utc": datetime.now(timezone.utc).isoformat(),
        "revision": revision,
        "run_id": output.name,
        "sha256": hashes,
        "environment": environment(config["mysql_port"]),
        "config": config,
    }
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")


def differences(left, right):
    if left["version"] != 1 or right["version"] != 1:
        raise ValueError("Unsupported manifest version")
    if "fixture" in left or "fixture" in right or "fixtures.py" in left["sha256"] or "fixtures.py" in right["sha256"]:
        if not left.get("fixture") or left["fixture"] != right.get("fixture"):
            yield f"fixture: {left.get('fixture')} -> {right.get('fixture')}"
    for group in ("environment", "config", "sha256"):
        a, b = left[group], right[group]
        for key in sorted(a.keys() | b.keys()):
            if left["revision"] != right["revision"] and group == "sha256" and key in {
                "application.jar", "revision.txt", "schema.sql"
            }:
                continue
            if a.get(key) is None or b.get(key) is None or a[key] != b[key]:
                yield f"{group}.{key}: {a.get(key)!r} -> {b.get(key)!r}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifests", type=Path, nargs="+")
    args = parser.parse_args()
    if len(args.manifests) < 2:
        parser.error("Provide at least two manifest.json files")
    reference = json.loads(args.manifests[0].read_text())
    # Repeated runs of either revision must reuse the exact build.
    builds = {reference["revision"]: reference}
    mismatch = False
    for path in args.manifests[1:]:
        other = json.loads(path.read_text())
        baseline = builds.get(other["revision"], reference)
        builds.setdefault(other["revision"], other)
        print(f"{path}: {baseline['revision']} vs {other['revision']}")
        for change in differences(baseline, other):
            mismatch = True
            print("  " + change)
    raise SystemExit(int(mismatch))

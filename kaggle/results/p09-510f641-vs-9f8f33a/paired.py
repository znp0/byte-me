"""Kaggle CPU script. Set JOB at the top of each copy uploaded to Kaggle."""
JOB = "api"

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
import traceback

REVISIONS = ["510f641", "9f8f33a"]
BASE = dict(runs=3, levels=[20], duration="30s", warmup="10s", cooldown_s=5,
            sample_interval_s=2, jvm=["-Xms512m", "-Xmx3g"])
PROFILES = {
    "api": {"api": dict(apis=["foods", "search", "cart", "login", "cart_write"])},
    "mixed": {
        "control": dict(executor="constant-arrival-rate", arrival_vus=30, mixed_load={"foods": 30, "cart": 20}),
        "mixed": dict(executor="constant-arrival-rate", arrival_vus=30,
                      mixed_load={"foods": 30, "cart": 20, "login": 20}),
    },
    "orders": {
        "orders": dict(apis=["orders"], order_count=10000, menu_extra=1000, order_size=50,
                       order_status="PENDING", order_type="DELIVERY",
                       order_statuses=["PENDING", "PENDING", "COMPLETED", "CANCELLED", "SHIPPING"]),
        "same": dict(apis=["checkout"], checkout_mode="same"),
        "distinct": dict(apis=["checkout"], checkout_mode="distinct"),
    },
}


def install():
    os.environ.update(DEBIAN_FRONTEND="noninteractive", K6_NO_USAGE_REPORT="true")
    subprocess.run(["apt-get", "update", "-qq"], check=False)
    subprocess.run(["apt-get", "install", "-qq", "-y", "openjdk-21-jdk", "mysql-server", "gnupg", "curl"],
                   check=True)
    keyring = "/usr/share/keyrings/k6-archive-keyring.gpg"
    subprocess.run(["gpg", "-k"], check=False)
    subprocess.run(["gpg", "--no-default-keyring", "--keyring", keyring, "--keyserver",
                    "hkp://keyserver.ubuntu.com:80", "--recv-keys", "C5AD17C747E3415A3642D57D77C6C491D6AC1D69"],
                   check=True)
    Path("/etc/apt/sources.list.d/k6.list").write_text(f"deb [signed-by={keyring}] https://dl.k6.io/deb stable main\n")
    subprocess.run(["apt-get", "update", "-qq"], check=False)
    subprocess.run(["apt-get", "install", "-qq", "-y", "k6"], check=True)
    subprocess.run(["service", "mysql", "start"], check=True)


def prepare(source, root):
    subprocess.run(["sha256sum", "-c", "hashes.txt"], cwd=source, check=True)
    hashes = {name: digest for digest, name in
              (line.split() for line in (source / "hashes.txt").read_text().splitlines())}
    for rev in REVISIONS:
        folder = root / rev
        folder.mkdir()
        names = {"application.jar": f"application-{rev}.jar", "revision.txt": f"revision-{rev}.txt"}
        for name in ["runner.py", "manifest.py", "fixtures.py", "benchmark.py", "telemetry.py",
                     "load.js", "mixed.js", "seed.sql"]:
            names[name] = name
        if rev == "510f641":
            names["schema.sql"] = "schema.sql"
        for dest, src in names.items():
            shutil.copyfile(source / src, folder / dest)
        (folder / "SHA256SUMS").write_text("".join(f"{hashes[src]}  {dest}\n" for dest, src in names.items()))


def execute(root, dest, rev, config):
    print("Starting", dest, rev, config, flush=True)
    dest.mkdir(exist_ok=True, parents=True)
    path = dest / "settings.json"
    path.write_text(json.dumps(config, indent=2) + "\n")
    with (dest / f"{rev}.log").open("w") as log:
        run = subprocess.run([sys.executable, root / rev / "runner.py", "--config", path, "--output", dest],
                             stdout=log, stderr=subprocess.STDOUT)
    if run.returncode:
        for file in [dest / f"{rev}.log", *dest.rglob("runner.log"), *dest.rglob("server.log"), *dest.rglob("*-k6.log")]:
            print(file, file.read_text()[-2500:], flush=True)
        run.check_returncode()
    print("Completed", dest.name, rev, flush=True)


def main():
    out = Path("/kaggle/working") / JOB
    out.mkdir()
    source = next(Path("/kaggle/input").rglob("hashes.txt")).parent
    with TemporaryDirectory() as tmp:
        root = Path(tmp)
        prepare(source, root)
        install()
        for profile, settings in PROFILES[JOB].items():
            config = dict(BASE, **settings)
            smoke = dict(config, runs=1, levels=[2], duration="3s", warmup="2s", cooldown_s=1)
            if "mixed_load" in config:
                smoke.update(arrival_vus=3, mixed_load={api: 2 for api in config["mixed_load"]})
            for rev in REVISIONS:
                execute(root, out / "smoke" / profile, rev, smoke)
        for i, (profile, settings) in enumerate(PROFILES[JOB].items()):
            for rev in REVISIONS[::(-1 if i % 2 else 1)]:
                time.sleep(BASE["cooldown_s"])
                execute(root, out / "formal" / profile, rev, dict(BASE, **settings))
    (out / "completed.txt").write_text("completed\n")


if __name__ == "__main__":
    try:
        main()
    except Exception:
        traceback.print_exc()
        Path("/kaggle/working/failure.txt").write_text(traceback.format_exc())
        raise

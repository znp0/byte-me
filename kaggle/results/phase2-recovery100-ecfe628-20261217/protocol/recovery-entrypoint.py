PROTOCOL_SHA = '23a3f4cc8226a58bbf320221b971b46bfb099970201795f6a4720682720dfe6f'
EXECUTION_MODE = 'interactive-draft'
"""Run the frozen quick100 comparison inside a fresh Kaggle CPU session."""
from datetime import datetime, timezone
import csv
import hashlib
import json
import os
from pathlib import Path
import queue
import shutil
import subprocess
import sys
import threading
import time
import zipfile

WORK = Path('/kaggle/working')
assert WORK.is_dir(), 'Run this entry point on Kaggle'
assert not Path('/dev/nvidia0').exists(), 'Use a CPU session'
started = time.time()
inputs = list(Path('/kaggle/input').rglob('quick100-20261217.json'))
assert len(inputs) == 1, 'Attach exactly one frozen quick100 dataset'
INPUT = inputs[0].parent
assert hashlib.sha256(inputs[0].read_bytes()).hexdigest() == '1e943df3c1ba570dcbffa7b20059076594ac15615b8ffd8441d7e8276dd835ae'
recovery_protocol = WORK / 'recovery-protocol.json'
recovery_protocol.write_text('{\n  "version": 1,\n  "id": "phase2-recovery100-ecfe628-20261217",\n  "common": {\n    "duration": "20s",\n    "warmup": "10s",\n    "runs": 2,\n    "cooldown_s": 3,\n    "levels": [\n      100\n    ],\n    "sample_interval_s": 5,\n    "sample_timeout_s": 1,\n    "jvm": [\n      "-Xms2g",\n      "-Xmx6g"\n    ],\n    "hikari_maximum_pool_size": 50,\n    "tomcat_max_threads": 200,\n    "collect_checkout_queue": false\n  },\n  "groups": {\n    "recovery100": [\n      {\n        "name": "reads",\n        "config": {\n          "apis": [\n            "foods",\n            "search",\n            "cart"\n          ]\n        }\n      },\n      {\n        "name": "login",\n        "config": {\n          "apis": [\n            "login"\n          ],\n          "levels": [\n            25\n          ]\n        }\n      },\n      {\n        "name": "cart-write",\n        "config": {\n          "apis": [\n            "cart_write"\n          ],\n          "cart_size": 10\n        }\n      },\n      {\n        "name": "orders-filtered",\n        "config": {\n          "apis": [\n            "orders"\n          ],\n          "levels": [\n            25\n          ],\n          "menu_extra": 100,\n          "order_count": 1000,\n          "order_size": 20,\n          "order_page": 2,\n          "order_status": "PENDING",\n          "order_type": "DELIVERY"\n        }\n      },\n      {\n        "name": "checkout-same",\n        "config": {\n          "apis": [\n            "checkout"\n          ],\n          "cart_size": 10,\n          "checkout_mode": "same",\n          "warmup": "10s"\n        }\n      },\n      {\n        "name": "checkout-distinct",\n        "config": {\n          "apis": [\n            "checkout"\n          ],\n          "cart_size": 10,\n          "checkout_mode": "distinct",\n          "warmup": "10s"\n        }\n      },\n      {\n        "name": "mixed-without-login",\n        "config": {\n          "executor": "constant-arrival-rate",\n          "mixed_load": {\n            "foods": 150,\n            "cart": 100\n          },\n          "arrival_vus": 50,\n          "levels": [\n            1\n          ]\n        }\n      },\n      {\n        "name": "mixed-login-30",\n        "config": {\n          "executor": "constant-arrival-rate",\n          "mixed_load": {\n            "foods": 150,\n            "cart": 100,\n            "login": 30\n          },\n          "arrival_vus": 30,\n          "levels": [\n            1\n          ]\n        }\n      },\n      {\n        "name": "mixed-checkout",\n        "config": {\n          "executor": "constant-arrival-rate",\n          "mixed_load": {\n            "checkout": 40,\n            "foods": 100,\n            "cart": 50\n          },\n          "arrival_vus": 30,\n          "levels": [\n            1\n          ],\n          "cart_size": 10,\n          "warmup": "10s"\n        }\n      }\n    ]\n  },\n  "request_thresholds": {\n    "p95_ms": 500,\n    "p99_ms": 1200,\n    "http_failed_rate": 0.01,\n    "check_rate": 0.99\n  },\n  "notes": [\n    "Phase 1 510f641 vs current master ecfe628 in one Kaggle CPU session; identical frozen harness, fixtures and settings on both revisions.",\n    "All nine original case types retained; 54 fresh JVM/database runs, 96 API measurements; 3 repetitions, 10s warm-up, 30s measurement, 3s cooldown.",\n    "At most 100 customer accounts / concurrent VUs in every case. Login and Orders use 25 VUs. Mixed login uses 30 VUs per scenario (90 total). Mixed checkout uses 40 one-time buyers and two read pools of 30 VUs (100 total).",\n    "Orders fixture reduced from 10000 to 1000 generated orders; extra menu reduced from 1000 to 100; page size 20. This is a new reduced-load protocol, not comparable numerically with the previous 200-user Kaggle run.",\n    "Current master removes checkout admission, keeps BCrypt concurrency 2 / no waiting, retains row locks and transaction/DB timeouts, and improves cart quantity updates and batch stock reservation.",\n    "Real BCrypt logins, owner checks, warm-up reset, persisted-order/stock/cart audits, telemetry, raw JSON and threshold/load failures are retained.",\n    "Standalone checkout is a finite burst of 100 customers; mixed checkout uses 40. Report purchase counts and latency, not sustained checkout RPS.",\n    "No local benchmark measurements are used as report evidence; runtime depends on Kaggle allocation and package installation.",\n    "Recovery attempt: Kaggle closed the original draft after45/54 runs and did not preserve its working directory. No original measurements are included. Two repetitions and20s measurement reduce elapsed time; report individual repetitions and min-max with limited repeatability evidence.",\n    "Checkpoint ZIPs are written after each case/revision and downloaded to the controller. All measurements remain on Kaggle CPU."\n  ],\n  "artifacts": {\n    "before": {\n      "revision": "510f6415b6af535ceec77213f0b0c7d5082123f7",\n      "sha256": {\n        "application.jar": "fad6169777f0f63d2dfc78f766a474f0725e6baed264fedfe728996a69b0b04e",\n        "benchmark.py": "d0748a962d4bb05e9aeed8948e31d8499897058864056b632ce553c999b01d5f",\n        "fixtures.py": "c92a9bec7ab8469ec7ff4c32f87e07b0a79d438850addf512373c05082a505e5",\n        "load.js": "ac4b098048834cf2ccea8bc4af21af7c53603945e6d27ce4a3a5af24ac0a47cf",\n        "manifest.py": "3b06f7f3f6d646967ef1a7ae09900d9d82844608e584d5f95b2e37b0bafb1c6d",\n        "mixed.js": "17fc2fdc01a2bb31819eb76efaeccdb76d172c739779b6c9b01d96f57bc11ead",\n        "mysql_client.py": "796658d1919d680b8621edbfb590ebc02fe533ff167a70532c1757f640239969",\n        "revision.txt": "4d0b8d6d7782b95ff857d241320a4eaddf7dd5663df2454dd2c73571fc587d45",\n        "runner.py": "1eecbe4c22bad08633814255cf1baab3f65f886545247ddc1b56ee1fb2a7b52e",\n        "schema.sql": "eff58721da9ba057b90d608b312fb450d9a6955fb133731ce03a6f9368f8dd07",\n        "seed.sql": "b7d7502195086b9c0e728b4085f9a5035c8575e50773ff98d3e7408dda155c4e",\n        "telemetry.py": "5010f495b544072c3ad7188bda6d11194ccf59536630330c16a59e39c4857059"\n      }\n    },\n    "after": {\n      "revision": "ecfe6282f41fd2a1bdf841db132c0c72a21e4906",\n      "sha256": {\n        "application.jar": "268ab570f2f63e728911f179eca8419922908281044a91257192acff267580c6",\n        "benchmark.py": "d0748a962d4bb05e9aeed8948e31d8499897058864056b632ce553c999b01d5f",\n        "fixtures.py": "c92a9bec7ab8469ec7ff4c32f87e07b0a79d438850addf512373c05082a505e5",\n        "load.js": "ac4b098048834cf2ccea8bc4af21af7c53603945e6d27ce4a3a5af24ac0a47cf",\n        "manifest.py": "3b06f7f3f6d646967ef1a7ae09900d9d82844608e584d5f95b2e37b0bafb1c6d",\n        "mixed.js": "17fc2fdc01a2bb31819eb76efaeccdb76d172c739779b6c9b01d96f57bc11ead",\n        "mysql_client.py": "796658d1919d680b8621edbfb590ebc02fe533ff167a70532c1757f640239969",\n        "revision.txt": "a261b4a7134bc78d315b83e685067e56c8a1ba1948f3fae50b4337504593c4f4",\n        "runner.py": "1eecbe4c22bad08633814255cf1baab3f65f886545247ddc1b56ee1fb2a7b52e",\n        "seed.sql": "b7d7502195086b9c0e728b4085f9a5035c8575e50773ff98d3e7408dda155c4e",\n        "telemetry.py": "5010f495b544072c3ad7188bda6d11194ccf59536630330c16a59e39c4857059"\n      }\n    }\n  }\n}\n')
assert hashlib.sha256(recovery_protocol.read_bytes()).hexdigest() == PROTOCOL_SHA
inputs = [recovery_protocol]
recovery_suite = Path('/kaggle/temp/recovery-suite.py')
recovery_suite.parent.mkdir(parents=True, exist_ok=True)
recovery_suite.write_text('"""Run a frozen BEFORE/AFTER protocol, retaining failed thresholds and raw evidence."""\nimport argparse\nimport hashlib\nimport importlib\nimport json\nfrom pathlib import Path\nimport shutil\nimport subprocess\nimport sys\nimport time\nimport traceback\nimport zipfile\n\n\nMODULES = ("runner", "benchmark", "fixtures", "manifest", "telemetry", "mysql_client")\n\n\ndef load_runner(dataset):\n    for name in MODULES:\n        sys.modules.pop(name, None)\n    sys.path.insert(0, str(dataset))\n    try:\n        return importlib.import_module("runner")\n    finally:\n        sys.path.pop(0)\n\n\ndef verify(dataset, expected):\n    subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=dataset, check=True)\n    module = load_runner(dataset)\n    revision, hashes = module.manifest.inputs(dataset)\n    if revision != expected["revision"] or hashes != expected["sha256"]:\n        raise ValueError("Dataset differs from the frozen protocol")\n\n\ndef render(notebook, outputs, config):\n    # Execute the original notebook\'s two reporting cells, including PNG export.\n    import matplotlib\n    matplotlib.use("Agg")\n    from IPython.display import display\n    namespace = dict(outputs=outputs, config=config, display=display)\n    for index in (4, 5):\n        source = "".join(notebook["cells"][index]["source"])\n        exec(compile(source, f"notebook-cell-{index}", "exec"), namespace)\n\n\ndef run_suite(protocol_path, group, before, after, notebook_path, output):\n    protocol = json.loads(protocol_path.read_text())\n    notebook = json.loads(notebook_path.read_text())\n    datasets = dict(before=before.resolve(), after=after.resolve())\n    output.mkdir(parents=True, exist_ok=False)\n    frozen = output / "inputs"\n    frozen.mkdir()\n    shutil.copy(protocol_path, frozen / "protocol.json")\n    shutil.copy(notebook_path, frozen / "benchmark.ipynb")\n    shutil.copy(__file__, frozen / "run-baseline-suite.py")\n    inputs = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in frozen.iterdir()}\n    (frozen / "sha256.json").write_text(json.dumps(inputs, indent=2) + "\\n")\n    for label, dataset in datasets.items():\n        verify(dataset, protocol["artifacts"][label])\n    records = []\n    try:\n        for index, case in enumerate(protocol["groups"][group]):\n            order = ("before", "after") if index % 2 == 0 else ("after", "before")\n            for label in order:\n                record = dict(case=case["name"], revision=label, started_utc=time.time())\n                print("CASE", group, case["name"], label, flush=True)\n                try:\n                    runner = load_runner(datasets[label])\n                    config = runner.Config(**dict(protocol["common"], **case["config"]))\n                    paths = runner.run(output / "raw" / case["name"] / label, config)\n                    record["outputs"] = [str(p.relative_to(output)) for p in paths]\n                    record["measurement_completed"] = True\n                    render(notebook, paths, config)\n                    record["plots_completed"] = True\n                except Exception as exc:\n                    traceback.print_exc()\n                    record["error"] = type(exc).__name__ + ": " + str(exc)\n                record["finished_utc"] = time.time()\n                records.append(record)\n                (output / "suite-report.json").write_text(json.dumps(dict(\n                    protocol=protocol["id"], group=group, records=records), indent=2) + "\\n")\n                # Archive only between measured case/revision blocks, atomically.\n                temporary = output.parent / "checkpoint.tmp.zip"\n                with zipfile.ZipFile(temporary, "w", zipfile.ZIP_DEFLATED, compresslevel=3) as archive:\n                    for path in output.rglob("*"):\n                        if path.is_file():\n                            archive.write(path, path.relative_to(output))\n                temporary.replace(output.parent / "checkpoint.zip")\n                print("CHECKPOINT", len(records), flush=True)\n\n    finally:\n        bundle = output.parent / (output.name + ".zip")\n        with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as archive:\n            for path in output.rglob("*"):\n                if path.is_file():\n                    archive.write(path, path.relative_to(output))\n        print("EVIDENCE", bundle, flush=True)\n    if any(not r.get("plots_completed") for r in records):\n        raise RuntimeError("Some suite cases failed; inspect suite-report.json and raw logs")\n\n\nif __name__ == "__main__":\n    parser = argparse.ArgumentParser(description=__doc__)\n    for name in ("protocol", "before", "after", "notebook", "output"):\n        parser.add_argument("--" + name, type=Path, required=True)\n    parser.add_argument("--group", required=True)\n    args = parser.parse_args()\n    run_suite(args.protocol, args.group, args.before, args.after, args.notebook, args.output)\n')
output = WORK / 'recovery100'
assert not output.exists(), 'Use a fresh session; preserve previous evidence'
session = dict(execution_mode=EXECUTION_MODE, started_utc=datetime.now(timezone.utc).isoformat(),
               protocol_sha256=PROTOCOL_SHA, machine='Kaggle CPU', controller='CLI/Jupyter', recovery_of_closed_attempt=True, prior_completed_runs_not_recovered=45, prior_measurement_rows_not_recovered=69)
(WORK / 'session.json').write_text(json.dumps(session, indent=2) + '\n')

def command(args, timeout):
    print('SETUP', args[0], datetime.now(timezone.utc).isoformat(), flush=True)
    subprocess.run(args, check=True, timeout=timeout)

apt = ['apt-get', '-o', 'Acquire::http::Timeout=20', '-o', 'Acquire::https::Timeout=20',
       '-o', 'Acquire::Retries=1']
command(apt + ['update', '-qq'], 300)
command(apt + ['install', '-y', '-qq', 'openjdk-21-jdk-headless', 'mysql-server',
               'openssl', 'curl', 'gnupg'], 900)
Path('/root/.gnupg').mkdir(mode=0o700, exist_ok=True)
command(['gpg', '--batch', '--no-default-keyring', '--keyring',
         '/usr/share/keyrings/k6-archive-keyring.gpg', '--keyserver',
         'hkp://keyserver.ubuntu.com:80', '--recv-keys',
         'C5AD17C747E3415A3642D57D77C6C491D6AC1D69'], 90)
Path('/etc/apt/sources.list.d/k6.list').write_text(
    'deb [signed-by=/usr/share/keyrings/k6-archive-keyring.gpg] https://dl.k6.io/deb stable main\n')
command(apt + ['update', '-qq'], 300)
command(apt + ['install', '-y', '-qq', 'k6=2.4.0'], 300)
command(['service', 'mysql', 'start'], 120)
os.environ['JAVA_HOME'] = '/usr/lib/jvm/java-21-openjdk-amd64'
os.environ['PATH'] = os.environ['JAVA_HOME'] + '/bin:' + os.environ['PATH']
os.environ['MPLBACKEND'] = 'Agg'
base = Path('/kaggle/temp/byteme-quick100')
base.mkdir(parents=True, exist_ok=False)
for label in ('before', 'after'):
    target = base / ('dataset-' + label)
    source = INPUT / target.name
    if source.is_dir():
        shutil.copytree(source, target)
    else:
        target.mkdir()
        with zipfile.ZipFile(INPUT / (target.name + '.zip')) as archive:
            for name in archive.namelist():
                assert (target / name).resolve().is_relative_to(target.resolve())
            archive.extractall(target)
    subprocess.run(['sha256sum', '-c', 'SHA256SUMS'], cwd=target, check=True)

suite = [sys.executable, str(recovery_suite), '--protocol', str(inputs[0]),
         '--group', 'recovery100', '--before', str(base / 'dataset-before'),
         '--after', str(base / 'dataset-after'), '--notebook',
         str(INPUT / 'byteme_kaggle_benchmark.ipynb'), '--output', str(output)]
try:
    with (WORK / 'suite.log').open('w', buffering=1) as log:
        with subprocess.Popen(suite, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True, bufsize=1) as process:
            pending = queue.Queue()
            def read_lines():
                try:
                    for line in process.stdout:
                        pending.put(line)
                finally:
                    pending.put(None)
            threading.Thread(target=read_lines, daemon=True).start()
            last_report = 0
            while True:
                try:
                    line = pending.get(timeout=20)
                except queue.Empty:
                    line = ''
                if line is None:
                    break
                if line:
                    log.write(line)
                    if line.startswith(('CASE ', 'Run ', 'Aggregate', 'Traceback', 'ValueError', 'RuntimeError', 'EVIDENCE', 'CHECKPOINT')):
                        print(line.rstrip(), flush=True)
                if time.monotonic() - last_report >= 30:
                    states = list(output.glob('raw/**/status.txt'))
                    rows = 0
                    for path in output.glob('raw/**/summary.csv'):
                        with path.open() as stream:
                            rows += len(list(csv.DictReader(stream)))
                    progress = dict(checked_utc=datetime.now(timezone.utc).isoformat(),
                                    completed_runs=sum(p.read_text().strip() == 'completed' for p in states),
                                    failed_runs=sum(p.read_text().strip() == 'failed' for p in states),
                                    measurement_rows=rows, expected_runs=36, expected_rows=64)
                    (WORK / 'progress.json').write_text(json.dumps(progress, indent=2) + '\n')
                    print('PROGRESS', json.dumps(progress), flush=True)
                    last_report = time.monotonic()
            code = process.wait()
    (WORK / 'job-summary.json').write_text(json.dumps(dict(returncode=code,
        elapsed_s=time.time() - started), indent=2) + '\n')
    # Nonzero readiness is retained as evidence; correctness failures are never hidden.
    summary = subprocess.run([sys.executable, str(INPUT / 'summarize-baseline.py'),
                              str(WORK), '--protocol', str(inputs[0])],
                             env=dict(os.environ, PYTHONPATH=str(base / 'dataset-after')))
    assert code == 0, 'Suite failed; inspect suite.log'
finally:
    if output.exists():
        for name in ('session.json', 'progress.json', 'job-summary.json', 'suite.log',
                     'comparison.csv', 'telemetry.csv', 'validation.json'):
            if (WORK / name).exists():
                shutil.copy2(WORK / name, output / name)
        shutil.make_archive(str(output), 'zip', output)
print('EVIDENCE /kaggle/working/recovery100.zip', flush=True)

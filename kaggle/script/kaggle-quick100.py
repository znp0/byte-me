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
assert hashlib.sha256(inputs[0].read_bytes()).hexdigest() == PROTOCOL_SHA
output = WORK / 'quick100'
assert not output.exists(), 'Use a fresh session; preserve previous evidence'
session = dict(execution_mode=EXECUTION_MODE, started_utc=datetime.now(timezone.utc).isoformat(),
               protocol_sha256=PROTOCOL_SHA, machine='Kaggle CPU', controller='CLI/Jupyter')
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

suite = [sys.executable, str(INPUT / 'run-baseline-suite.py'), '--protocol', str(inputs[0]),
         '--group', 'quick100', '--before', str(base / 'dataset-before'),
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
                    if line.startswith(('CASE ', 'Run ', 'Aggregate', 'Traceback', 'ValueError', 'RuntimeError', 'EVIDENCE')):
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
                                    measurement_rows=rows, expected_runs=54, expected_rows=96)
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
print('EVIDENCE /kaggle/working/quick100.zip', flush=True)

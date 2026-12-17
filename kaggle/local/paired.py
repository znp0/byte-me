"""Small paired experiments; all measured processes share this container's cgroup."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, '/scripts')
import runner
import manifest

MODULES = ('runner.py', 'benchmark.py', 'fixtures.py', 'manifest.py', 'telemetry.py',
           'mysql_client.py', 'load.js', 'mixed.js')
PROFILES = {
    'checkout': [('same', dict(apis=['checkout'], levels=[200], cart_size=10, checkout_mode='same')),
                 ('distinct', dict(apis=['checkout'], levels=[200], cart_size=10, checkout_mode='distinct'))],
    'login': [('login', dict(apis=['login'], levels=[50])),
              ('mixed-login', dict(executor='constant-arrival-rate', levels=[1], arrival_vus=100,
                                   mixed_load=dict(login=60, foods=300, cart=200)))],
    'cart': [('cart-write', dict(apis=['cart_write'], levels=[200], cart_size=10))],
    'smoke': [('cart-write', dict(apis=['cart_write'], levels=[2], cart_size=10))],
}


def preflight():
    limits = manifest.limits()
    affinity = sorted(os.sched_getaffinity(0))
    swap = Path('/sys/fs/cgroup/memory.swap.max').read_text().strip()
    if (limits != dict(cpu_quota_cores=4, memory_limit_bytes=30 * 1024**3)
            or affinity != [0, 2, 4, 6] or swap != '0'):
        raise RuntimeError(f'Wrong shared resource limits: {limits}, affinity={affinity}, swap={swap}')
    return dict(**limits, affinity=affinity, swap_max=swap,
                cpu_max=Path('/sys/fs/cgroup/cpu.max').read_text().strip())


def stage(source, destination):
    subprocess.run(['sha256sum', '-c', 'SHA256SUMS'], cwd=source, check=True,
                   stdout=subprocess.DEVNULL)
    destination.mkdir()
    for name in ('application.jar', 'seed.sql', 'revision.txt'):
        shutil.copy2(source / name, destination / name)
    if (source / 'schema.sql').exists():
        shutil.copy2(source / 'schema.sql', destination / 'schema.sql')
    for name in MODULES:
        shutil.copy2(Path('/scripts') / name, destination / name)
    hashes = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in destination.iterdir()}
    (destination / 'SHA256SUMS').write_text(''.join(f'{v}  {k}\n' for k, v in sorted(hashes.items())))
    return dict(revision=(destination / 'revision.txt').read_text().strip(), sha256=hashes)


def comparison(rows):
    groups = {}
    for row in rows:
        groups.setdefault((row['case'], row['api']), {}).setdefault(row['variant'], []).append(row)
    result = []
    for (case, api), variants in sorted(groups.items()):
        entry = dict(case=case, api=api)
        for variant, samples in variants.items():
            entry[variant] = dict(runs=len(samples))
            for key in ('successful_rps', 'successful_p95_ms', 'successful_requests',
                        'rejected_requests', 'error_requests', 'dropped_iterations', 'data_errors'):
                values = [float(s[key]) for s in samples if s.get(key) not in (None, '')]
                if values:
                    entry[variant][key] = dict(median=statistics.median(values), min=min(values), max=max(values))
        result.append(entry)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--profile', choices=PROFILES, required=True)
    parser.add_argument('--runs', type=int, choices=(1, 3), default=1)
    parser.add_argument('--duration', default='30s')
    parser.add_argument('--warmup', default='10s')
    parser.add_argument('--before-env', type=json.loads, default={})
    parser.add_argument('--after-env', type=json.loads, default={})
    args = parser.parse_args()
    out = Path('/output')
    if (out / 'experiment.json').exists():
        raise RuntimeError('Output already contains an experiment; use a new directory')
    record = dict(resource_limits=preflight(), profile=args.profile, repetitions=args.runs,
                  duration=args.duration, warmup=args.warmup, cases=[], status='running')
    with tempfile.TemporaryDirectory() as tmp:
        datasets = {label: Path(tmp) / label for label in ('before', 'after')}
        record['artifacts'] = {label: stage(Path('/data') / label, path) for label, path in datasets.items()}
        (out / 'experiment.json').write_text(json.dumps(record, indent=2) + '\n')
        rows = []
        mysql_log = (out / 'mysql.log').open('w')
        mysql = subprocess.Popen(['docker-entrypoint.sh', 'mysqld', '--bind-address=127.0.0.1',
                                  '--performance-schema=ON'], stdout=mysql_log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 120
            while subprocess.run(['mysqladmin', '--protocol=TCP', '-h127.0.0.1', 'ping', '--silent'], stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL).returncode:
                if mysql.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError('MySQL startup failed; see mysql.log')
                time.sleep(1)
            record['environment'] = manifest.environment()
            for pair in range(args.runs):
                for case, settings in PROFILES[args.profile]:
                    for label in (('before', 'after') if pair % 2 == 0 else ('after', 'before')):
                        cfg = runner.Config(**dict(settings, runs=1, duration=args.duration, warmup=args.warmup,
                            cooldown_s=1, collect_checkout_queue=False,
                            jvm=['-Xms2g', '-Xmx6g', '-XX:ActiveProcessorCount=4'],
                            app_env=getattr(args, label + '_env')))
                        folder = out / f'pair-{pair + 1}' / case / label
                        folder.mkdir(parents=True)
                        config_file = folder / 'input.json'
                        from dataclasses import asdict
                        config_file.write_text(json.dumps(asdict(cfg), indent=2) + '\n')
                        print(f'PAIR {pair+1}/{args.runs} {case} {label}', flush=True)
                        started = time.monotonic()
                        with (folder / 'run.log').open('w') as log:
                            subprocess.run([sys.executable, str(datasets[label] / 'runner.py'),
                                '--config', str(config_file), '--output', str(folder)],
                                env=dict(os.environ, BENCHMARK_MYSQL_PID=str(mysql.pid)),
                                stdout=log, stderr=subprocess.STDOUT, check=True, timeout=900)
                        manifests = list(folder.rglob('manifest.json'))
                        if len(manifests) != 1:
                            raise RuntimeError('Expected exactly one completed measurement')
                        data = json.loads(manifests[0].read_text())
                        run = manifests[0].parent
                        if (run / 'status.txt').read_text().strip() != 'completed':
                            raise RuntimeError('Incomplete run')
                        current = list(csv.DictReader((run / 'summary.csv').open()))
                        for row in current:
                            rows.append(dict(pair=pair+1, case=case, variant=label, **row))
                        # Allow only the explicitly declared tuning delta between sides.
                        reference = next((r['manifest'] for r in record['cases'] if r['case'] == case), None)
                        if reference:
                            normalized = json.loads(json.dumps(data))
                            normalized['config']['app_env'] = reference['config']['app_env']
                            differences = list(manifest.differences(reference, normalized))
                            if differences:
                                raise RuntimeError(f'Incomparable runs: {differences}')
                        record['cases'].append(dict(pair=pair+1, case=case, variant=label,
                                                   elapsed_s=time.monotonic()-started, manifest=data))
                        record['comparison'] = comparison(rows)
                        (out / 'experiment.json').write_text(json.dumps(record, indent=2) + '\n')
                        keys = sorted({key for row in rows for key in row})
                        with (out / 'measurements.csv').open('w') as csv_file:
                            writer = csv.DictWriter(csv_file, fieldnames=keys)
                            writer.writeheader()
                            writer.writerows(rows)
            record['status'] = 'completed'
        except BaseException:
            record['status'] = 'failed'
            raise
        finally:
            mysql.terminate()
            try:
                mysql.wait(timeout=30)
            except subprocess.TimeoutExpired:
                mysql.kill()
                mysql.wait()
            (out / 'experiment.json').write_text(json.dumps(record, indent=2) + '\n')
            mysql_log.close()


if __name__ == '__main__':
    main()

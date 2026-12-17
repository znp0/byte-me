"""Run a frozen BEFORE/AFTER protocol, retaining failed thresholds and raw evidence."""
import argparse
import hashlib
import importlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time
import traceback
import zipfile


MODULES = ("runner", "benchmark", "fixtures", "manifest", "telemetry", "mysql_client")


def load_runner(dataset):
    for name in MODULES:
        sys.modules.pop(name, None)
    sys.path.insert(0, str(dataset))
    try:
        return importlib.import_module("runner")
    finally:
        sys.path.pop(0)


def verify(dataset, expected):
    subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=dataset, check=True)
    module = load_runner(dataset)
    revision, hashes = module.manifest.inputs(dataset)
    if revision != expected["revision"] or hashes != expected["sha256"]:
        raise ValueError("Dataset differs from the frozen protocol")


def render(notebook, outputs, config):
    # Execute the original notebook's two reporting cells, including PNG export.
    import matplotlib
    matplotlib.use("Agg")
    from IPython.display import display
    namespace = dict(outputs=outputs, config=config, display=display)
    for index in (4, 5):
        source = "".join(notebook["cells"][index]["source"])
        exec(compile(source, f"notebook-cell-{index}", "exec"), namespace)


def run_suite(protocol_path, group, before, after, notebook_path, output):
    protocol = json.loads(protocol_path.read_text())
    notebook = json.loads(notebook_path.read_text())
    datasets = dict(before=before.resolve(), after=after.resolve())
    output.mkdir(parents=True, exist_ok=False)
    frozen = output / "inputs"
    frozen.mkdir()
    shutil.copy(protocol_path, frozen / "protocol.json")
    shutil.copy(notebook_path, frozen / "benchmark.ipynb")
    shutil.copy(__file__, frozen / "run-baseline-suite.py")
    inputs = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in frozen.iterdir()}
    (frozen / "sha256.json").write_text(json.dumps(inputs, indent=2) + "\n")
    for label, dataset in datasets.items():
        verify(dataset, protocol["artifacts"][label])
    records = []
    try:
        for index, case in enumerate(protocol["groups"][group]):
            order = ("before", "after") if index % 2 == 0 else ("after", "before")
            for label in order:
                record = dict(case=case["name"], revision=label, started_utc=time.time())
                print("CASE", group, case["name"], label, flush=True)
                try:
                    runner = load_runner(datasets[label])
                    config = runner.Config(**dict(protocol["common"], **case["config"]))
                    paths = runner.run(output / "raw" / case["name"] / label, config)
                    record["outputs"] = [str(p.relative_to(output)) for p in paths]
                    record["measurement_completed"] = True
                    render(notebook, paths, config)
                    record["plots_completed"] = True
                except Exception as exc:
                    traceback.print_exc()
                    record["error"] = type(exc).__name__ + ": " + str(exc)
                record["finished_utc"] = time.time()
                records.append(record)
                (output / "suite-report.json").write_text(json.dumps(dict(
                    protocol=protocol["id"], group=group, records=records), indent=2) + "\n")
                # Archive only between measured case/revision blocks, atomically.
                temporary = output.parent / "checkpoint.tmp.zip"
                with zipfile.ZipFile(temporary, "w", zipfile.ZIP_DEFLATED, compresslevel=3) as archive:
                    for path in output.rglob("*"):
                        if path.is_file():
                            archive.write(path, path.relative_to(output))
                temporary.replace(output.parent / "checkpoint.zip")
                print("CHECKPOINT", len(records), flush=True)

    finally:
        bundle = output.parent / (output.name + ".zip")
        with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
            for path in output.rglob("*"):
                if path.is_file():
                    archive.write(path, path.relative_to(output))
        print("EVIDENCE", bundle, flush=True)
    if any(not r.get("plots_completed") for r in records):
        raise RuntimeError("Some suite cases failed; inspect suite-report.json and raw logs")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("protocol", "before", "after", "notebook", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--group", required=True)
    args = parser.parse_args()
    run_suite(args.protocol, args.group, args.before, args.after, args.notebook, args.output)

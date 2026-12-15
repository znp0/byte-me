"""Archive the measurements from the three P0.9 jobs after they finish."""
import argparse
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile

import compare
from paired import PROFILES

ROOT = Path(__file__).resolve().parent


def collect(source, local):
    destination = ROOT / "local" if local else ROOT
    destination.mkdir(exist_ok=True)
    outputs = [source / job for job in PROFILES]
    for job in outputs:
        if (job / "completed.txt").read_text().strip() != "completed":
            raise ValueError(f"Unfinished job: {job}")
    with ZipFile(destination / "raw.zip", "x", compression=ZIP_DEFLATED, compresslevel=9) as archive:
        for directory in outputs:
            for file in sorted(directory.rglob("*")):
                # Keep measurements and k6 diagnostics, omit environment and application logs.
                if not file.is_file() or (file.suffix == ".log" and
                                         not file.name.endswith(("-k6.log", "-warmup.log"))):
                    continue
                if file.suffix not in {".json", ".txt", ".csv", ".log"} and file.name != "SHA256SUMS":
                    continue
                data = file.read_bytes()
                if re.search(rb"(?i)(Bearer [A-Za-z0-9._-]{12,}|BEGIN PRIVATE KEY|accessToken.{0,8}eyJ|"
                             rb"password[=:][^ ]{6,}|eyJ[A-Za-z0-9_-]{20,}\.eyJ)", data):
                    raise ValueError(f"Potential credentials in {file}")
                archive.writestr(file.relative_to(source).as_posix(), data)
    compare.main(local)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=Path, help="Directory containing api/, mixed/ and orders/")
    parser.add_argument("--local", action="store_true", help="Archive the separate local control runs")
    args = parser.parse_args()
    if args.source:
        collect(args.source, args.local)
    elif args.local:
        parser.error("--local needs --source")
    else:
        with TemporaryDirectory() as temp:
            for job in PROFILES:
                kernel = f"mtuong1031/byteme-p09-{job}-9f8f33a"
                subprocess.run(["kaggle", "kernels", "output", kernel, "-p", temp, "--page-size", "200",
                                "--file-pattern", f"^{job}/", "-q"], check=True)
            collect(Path(temp), False)

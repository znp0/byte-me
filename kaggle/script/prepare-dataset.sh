#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
revision=$(git rev-parse --verify "${1:-510f641}^{commit}")
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
git archive "$revision" | tar -x -C "$build"
(
    cd "$build"
    bash mvnw -B -DskipTests package
)
dataset=kaggle/dataset/benchmark
mkdir -p "$dataset"
db="$build/src/main/resources/db"
cp "$build/target/application.jar" "$db/seed.sql" "$dataset/"
schema=()
if [[ -d "$db/migration" ]]; then
    # A previous baseline build may have left a standalone schema here.
    rm -f "$dataset/schema.sql"
else
    cp "$db/schema.sql" "$dataset/"
    schema=(schema.sql)
fi
cp kaggle/script/{benchmark.py,load.js,mixed.js,manifest.py,runner.py,fixtures.py,telemetry.py,mysql_client.py} "$dataset/"
cd "$dataset"
echo "$revision" > revision.txt
sha256sum application.jar "${schema[@]}" seed.sql revision.txt benchmark.py load.js mixed.js manifest.py runner.py fixtures.py telemetry.py mysql_client.py > SHA256SUMS
cat revision.txt SHA256SUMS

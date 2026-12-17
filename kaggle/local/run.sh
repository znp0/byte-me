#!/usr/bin/env bash
set -euo pipefail
if (( $# < 4 )); then
  echo 'Usage: bash kaggle/local/run.sh BEFORE_DATASET AFTER_DATASET OUTPUT PROFILE [paired.py options]' >&2
  exit 2
fi
before=$(realpath "$1")
after=$(realpath "$2")
mkdir -p "$3"
output=$(realpath "$3")
profile=$4
shift 4
source_dir=$(cd "$(dirname "$0")" && pwd)
image=byteme-local-bench:cpu4
fingerprint=$(cat "$source_dir/Dockerfile" "$(command -v k6)" | sha256sum | cut -d ' ' -f1)
cached=$(docker image inspect --format '{{index .Config.Labels "byteme.tools"}}' "$image" 2>/dev/null || true)
if [[ "$cached" != "$fingerprint" ]]; then
  context=$(mktemp -d)
  trap 'rm -rf "$context"' EXIT
  cp "$source_dir/Dockerfile" "$context/"
  cp "$(command -v k6)" "$context/k6"
  docker build --label "byteme.tools=$fingerprint" -t "$image" "$context"
fi
docker run --rm --init --network=none \
  --cpus=4 --cpuset-cpus=0,2,4,6 --memory=30g --memory-swap=30g \
  -e MYSQL_ALLOW_EMPTY_PASSWORD=yes \
  -v "$before:/data/before:ro" -v "$after:/data/after:ro" \
  -v "$output:/output" -v "$source_dir:/harness:ro" \
  -v "$source_dir/../script:/scripts:ro" \
  "$image" python3 /harness/paired.py --profile "$profile" "$@"

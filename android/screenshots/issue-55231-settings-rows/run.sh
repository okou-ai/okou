#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
images=()
for preset in light dark narrow-light narrow-dark; do
  for state in default-loading default-unavailable image-model-off check-choice radio-choice model-account notifications; do
    images+=("$state-$preset.png")
  done
done
bash android/scripts/capture-screenshot-scenario.sh "$scenario" "${images[@]}"

#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
  failed.png bubble.png viewer-failed.png viewer.png return.png keyboard.png narrow-dark.png narrow-large.png

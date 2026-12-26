#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
  settings-light.png settings-dark.png card-light.png card-dark.png recovery-light.png recovery-dark.png

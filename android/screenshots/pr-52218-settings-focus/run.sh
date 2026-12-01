#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  overview.png overview-focus.png switch-focus.png accounts-switching.png accounts-confirmed.png \
  update-row.png update-focus-restored.png

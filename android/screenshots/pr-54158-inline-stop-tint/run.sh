#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  inline-stop-light.png inline-stop-dark.png toolbar-stop-light.png toolbar-stop-dark.png \
  completion-mark-light.png completion-mark-dark.png

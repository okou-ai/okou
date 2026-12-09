#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  settings-light.png settings-dark.png settings-320dp-200-light.png settings-320dp-200-dark.png

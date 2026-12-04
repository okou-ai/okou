#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  confirmed-light.png active-preview.png save-rollback.png confirmed-dark.png narrow.png large-font.png

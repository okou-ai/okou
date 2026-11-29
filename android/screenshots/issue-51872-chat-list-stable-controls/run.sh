#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  wide-populated.png wide-empty.png wide-restored.png \
  large-populated.png large-empty.png large-restored.png \
  short-loading.png short-failure.png short-empty.png

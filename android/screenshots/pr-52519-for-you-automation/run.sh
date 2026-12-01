#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  for-you-paused-automation-phone.png for-you-paused-automation-wide.png \
  for-you-paused-automation-narrow.png for-you-paused-automation-processing.png

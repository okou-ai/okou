#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-history-refreshing.png 02-history-settled.png \
  03-resources-refreshing.png 04-resources-settled.png \
  05-running-stale.png 06-running-third-retry.png

#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  credit-expiry-ready.png credit-expiry-pending.png credit-expiry-failed.png \
  credit-expiry-acknowledged.png

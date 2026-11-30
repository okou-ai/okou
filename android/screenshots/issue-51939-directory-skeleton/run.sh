#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  phone-workflows-loading.png phone-workflows-loaded.png \
  wide-workflows-loading.png wide-workflows-loaded.png \
  phone-connectors-loading.png phone-connectors-loaded.png \
  wide-connectors-loading.png wide-connectors-loaded.png

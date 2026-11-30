#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  default-loading.png default-loaded.png large-loading.png large-loaded.png \
  default-unread-loading.png default-unread-loaded.png

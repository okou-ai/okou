#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  unread-loading-light.png unread-populated-light.png filter-menu-light.png \
  unread-empty-light.png muted-populated-dark.png overflow-filter-dark.png muted-large-dark.png

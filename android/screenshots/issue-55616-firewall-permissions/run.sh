#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  light-groups.png light-category-menu.png light-reset-menu.png \
  dark-groups.png dark-save-failure.png \
  short-large-refresh-failure.png short-large-save-failure.png

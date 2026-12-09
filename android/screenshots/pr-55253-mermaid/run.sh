#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  light-er.png light-xy.png light-pie.png light-gantt.png \
  dark-er.png dark-xy.png dark-pie.png dark-gantt.png dark-pie-viewer.png

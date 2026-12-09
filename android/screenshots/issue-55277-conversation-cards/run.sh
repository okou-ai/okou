#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  first-read-light.png first-read-dark.png first-read-320dp-200pct.png \
  link-checking-light.png \
  card-copy-light.png card-copy-dark.png card-copy-320dp-200pct.png

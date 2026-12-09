#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  licenses-about-light.png licenses-list-light.png licenses-detail-light.png \
  licenses-list-dark.png licenses-notices-dark.png \
  licenses-about-large.png licenses-list-large.png licenses-detail-large.png licenses-text-large.png

#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    pending.png form-light.png form-dark.png form-narrow.png form-compact.png \
    applying.png applied.png cancelled.png stale.png uncertain.png expired.png unavailable.png

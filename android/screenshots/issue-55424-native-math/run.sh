#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "$0")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    light.png dark.png wide-320dp-200pct.png wide-scrolled-320dp-200pct.png fallback.png

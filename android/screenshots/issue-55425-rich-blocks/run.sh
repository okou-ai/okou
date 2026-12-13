#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "$0")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    code-light.png code-dark.png table-light.png table-dark.png viewer-light.png viewer-dark.png \
    indented.png table-320dp-200pct.png table-scrolled-320dp-200pct.png code-320dp-200pct.png \
    image-card-light.png image-card-320dp-200pct.png styled-table-light.png \
    inline-table-light.png inline-table-320dp-200pct.png provisional-table.png

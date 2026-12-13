#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" palette-light.png palette-dark.png palette-320dp.png palette-selected.png workflow-light.png workflow-dark.png workflow-320dp.png

#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" preview-light.png snapshot-light.png upload-dark.png title-light.png reply-320dp-200pct.png

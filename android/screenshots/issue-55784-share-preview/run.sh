#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" chat-light.png selection-light.png preview-light.png snapshot-light.png reply-dark.png snapshot-dark.png reply-320dp-200pct.png reply-light-320dp-200pct.png trigger-light.png workflow-dark.png annotated-light.png upload-dark.png ordinary-light.png unicode-light.png

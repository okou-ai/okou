#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  workflow-wide.png connector-wide.png chat-options-wide.png \
  workflow-large-text.png connector-large-text.png chat-options-large-text.png

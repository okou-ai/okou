#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  dark-unfocused-empty.png dark-focused-empty.png light-multiline-ime.png inline-attachments.png

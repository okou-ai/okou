#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-oversized.png 02-replacement-picker.png 03-returned-draft.png 04-large-type.png \
  05-oversized-image.png 06-photo-picker.png 07-large-type-image.png

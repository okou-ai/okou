#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  catalog-files-phone-light.png document-preview-phone-light.png \
  catalog-edited-during-preview-wide-dark.png catalog-return-wide-dark.png \
  catalog-return-after-removal-wide-dark.png catalog-return-after-scope-change-wide-dark.png \
  catalog-return-after-neighbor-refresh-wide-dark.png

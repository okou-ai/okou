#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  search-preview-loading-phone.png search-preview-ready-phone.png \
  catalog-preview-loading-wide.png catalog-preview-ready-wide.png catalog-return-wide.png \
  catalog-file-image-ready-wide.png

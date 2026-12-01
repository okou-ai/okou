#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  search-image-loading-phone.png search-image-ready-phone.png \
  catalog-file-image-loading-wide.png catalog-file-image-ready-wide.png

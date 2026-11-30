#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  catalog-phone.png edge-loading-phone.png edge-failed-phone.png continued-photo-phone.png \
  edge-loading-wide-dark.png edge-failed-wide-dark.png continued-preview-wide-dark.png \
  chat-resources-return-wide-dark.png

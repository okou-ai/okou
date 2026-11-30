#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  inbox-menu.png archived.png muted.png restored.png reordered.png recalled.png rollback.png \
  reorder-origin.png reorder-viewport.png

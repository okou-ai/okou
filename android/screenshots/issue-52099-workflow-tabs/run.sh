#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  phone-instructions.png phone-automations.png phone-history.png \
  narrow-es-automations.png narrow-es-history.png wide-pinned-instructions.png

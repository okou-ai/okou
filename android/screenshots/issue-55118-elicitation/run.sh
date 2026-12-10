#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  card-pending.png form-light.png validation.png form-dark.png form-narrow.png \
  narrow-footer.png form-compact.png compact-footer.png response-submitted.png inline-confirmation.png

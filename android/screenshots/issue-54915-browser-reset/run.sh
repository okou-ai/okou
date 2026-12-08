#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  cloud-browser-request.png cloud-browser-continued.png codex-reset-request.png \
  codex-reset-confirmation.png codex-reset-already-redeemed.png

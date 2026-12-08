#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  workspace-plan.png wallet-consent-pending.png wallet-consent-authorized.png \
  wallet-spend-pending.png wallet-spend-stopped.png

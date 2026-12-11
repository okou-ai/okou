#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  banking-light.png banking-dark.png banking-narrow.png banking-short.png banking-short-status.png \
  browser-light.png browser-dark.png browser-narrow.png browser-short.png browser-short-status.png browser-validation.png \
  elicitation-light.png elicitation-dark.png elicitation-narrow.png elicitation-short.png elicitation-short-status.png

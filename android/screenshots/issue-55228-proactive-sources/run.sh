#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  proactive-light.png proactive-dark.png \
  proactive-large-light.png proactive-large-light-sources.png \
  proactive-large-dark.png proactive-large-dark-sources.png

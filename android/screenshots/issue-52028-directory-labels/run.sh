#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  320-en-standard-workflows.png 320-en-standard-connectors.png \
  320-en-large-workflows.png 320-en-large-connectors.png \
  344-es-standard-workflows.png 344-es-standard-connectors.png \
  344-es-large-workflows.png 344-es-large-connectors.png \
  344-en-large-workflows.png 344-en-large-connectors.png

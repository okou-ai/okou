#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  inbox-light.png loading-light.png read-failure.png suggestion-light.png \
  feedback-light.png action-failure.png card-action-failure.png direction-light.png \
  wide-dark.png wide-feedback-large.png automation-dark.png empty-dark.png

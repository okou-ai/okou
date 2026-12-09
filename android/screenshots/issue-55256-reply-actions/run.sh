#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  light-phone-actions.png light-phone-usage.png light-phone-share.png \
  dark-failed-actions.png dark-failed-usage.png wide-usage.png short-usage.png narrow-large-actions.png narrow-large-usage.png

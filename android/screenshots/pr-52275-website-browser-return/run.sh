#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  website-covered-phone.png website-browser-return-phone.png \
  website-covered-wide-dark.png website-browser-denied-wide-dark.png \
  linked-website-rechecking-phone.png linked-website-unavailable-phone.png

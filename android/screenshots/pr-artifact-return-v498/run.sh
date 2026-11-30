#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  website-covered-phone.png website-browser-return-phone.png \
  website-coverless-wide-dark.png website-source-return-wide-dark.png \
  image-source-return-phone.png image-denied-source-return-phone.png \
  image-hidden-source-return-phone.png \
  website-denied-source-return-phone.png website-hidden-source-return-phone.png \
  website-source-reappears-phone.png website-source-hidden-again-phone.png

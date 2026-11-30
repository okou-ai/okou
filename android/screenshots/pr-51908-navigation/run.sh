#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  phone-three-button-dark-app.png phone-three-button-light-app.png \
  phone-gesture-dark-app.png phone-gesture-light-app.png \
  wide-three-button-dark-app.png expanded-three-button-dark-app.png

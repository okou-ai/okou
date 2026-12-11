#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  light-read.png light-rejected.png light-unconfirmed.png light-expired.png \
  dark-read.png dark-rejected.png dark-unconfirmed.png dark-expired.png

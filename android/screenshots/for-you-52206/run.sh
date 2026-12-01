#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  with-source.png without-source.png dark-large.png short.png short-large.png tight-ime.png visible-edge.png

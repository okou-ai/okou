#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  resources-light.png resources-dark.png new-chat-disabled-light.png new-chat-disabled-dark.png

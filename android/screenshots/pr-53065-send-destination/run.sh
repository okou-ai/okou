#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  new-chat-outside-light.png new-chat-pending-light.png new-chat-locked-light.png \
  new-chat-long-dark-short.png for-you-existing-light.png for-you-new-dark-short.png

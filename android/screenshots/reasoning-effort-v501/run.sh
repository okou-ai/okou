#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  settings-model-phone.png settings-model-wide.png chat-model-phone.png chat-model-wide.png new-chat-model-phone.png existing-chat-effort-phone.png

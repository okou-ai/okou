#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  unread-loading-light.png unread-empty-light.png project-menu-light.png empty-project-light.png \
  update-project-menu-dark.png archived-empty-large-dark.png selected-chat-wide-dark.png \
  selected-chat-swipe-dark.png

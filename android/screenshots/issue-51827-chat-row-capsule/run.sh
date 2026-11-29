#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  normal-selected.png normal-chat-press.png normal-project-press.png \
  normal-swipe-left.png normal-swipe-right.png normal-restored.png \
  large-selected.png large-chat-press.png large-project-press.png \
  large-swipe-left.png large-swipe-right.png large-restored.png

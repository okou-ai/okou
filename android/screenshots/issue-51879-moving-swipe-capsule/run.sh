#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  normal-chat-press.png normal-project-press.png large-chat-press.png large-project-press.png \
  normal-ordinary-right.png normal-ordinary-left.png normal-selected-right.png normal-selected-left.png normal-restored.png \
  large-ordinary-right.png large-ordinary-left.png large-selected-right.png large-selected-left.png large-restored.png

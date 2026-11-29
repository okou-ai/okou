#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  normal-inbox.png normal-swipe-below.png normal-swipe-left.png normal-swipe-right.png \
  normal-restored.png normal-unread.png normal-empty.png \
  large-inbox.png large-swipe-left.png large-unread.png large-empty.png \
  short-compact.png short-text.png

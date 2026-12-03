#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-phone.png 02-keyboard.png 03-wide.png 04-short.png 05-queued.png \
  06-working.png 07-replying.png 08-stopped.png 09-failed.png 10-large-text.png \
  11-multiline-input.png 12-two-panes.png 13-toolbar-stop.png

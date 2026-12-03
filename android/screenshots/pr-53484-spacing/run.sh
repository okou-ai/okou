#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-complete-code.png 02-complete-text.png 03-complete-no-suggestion.png 04-complete-two-line.png \
  05-queued.png 06-working.png 07-replying.png 08-stopped.png 09-failed.png \
  10-large-completion.png 11-large-working.png 12-large-stopped.png 13-toolbar-stop.png \
  14-first-queued.png 15-composer-before-input.png 16-editor-single.png 17-keyboard-single.png \
  18-editor-multiline.png

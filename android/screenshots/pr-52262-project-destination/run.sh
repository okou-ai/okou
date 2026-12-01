#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  workspace-outside-light.png project-preselected-narrow-dark.png destination-chooser.png \
  project-name-keyboard.png switched-draft.png named-draft-keyboard.png \
  first-send-pending.png first-send-rejected.png first-send-confirmed.png

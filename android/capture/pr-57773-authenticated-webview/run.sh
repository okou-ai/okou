#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh \
  "$scenario_dir" \
  01-chat-browser-card-light.png \
  02-authenticated-webview-light.png \
  03-authenticated-webview-overflow-light.png \
  04-authenticated-webview-dark.png \
  05-authenticated-webview-error-light.png

#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" \
  quick-capture-light.png \
  quick-capture-dark.png \
  status-chats-light.png \
  status-chats-dark.png \
  status-chats-states.png \
  quick-settings-tiles.png \
  app-shortcuts.png

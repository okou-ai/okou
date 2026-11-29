#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-archived-light.png 02-search-keyboard.png 03-search-large-text.png \
  04-resources-dark.png 05-resources-mixed.png 06-search-failure-dark.png \
  07-history-dark.png 08-chat-connectors.png 09-model-accounts.png 10-search-short-text-only.png

#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  developer-light.png accounts-light.png credits-light.png account-light.png settings-light.png \
  developer-dark.png accounts-dark.png credits-dark.png account-dark.png settings-dark.png \
  developer-large-top.png developer-large-records.png accounts-large-top.png \
  accounts-large-action.png credits-large.png credits-large-workspace.png account-large.png settings-large.png

#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  base44-dark.png base44-policy-menu.png base44-rollback.png \
  calendar-large-text.png base44-account-wide.png base44-disconnect.png \
  base44-short.png base44-short-menu.png

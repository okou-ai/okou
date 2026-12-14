#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  drive.png once.png sending.png submitted.png gmail.png audience.png denied.png denied-sent.png file.png declined.png owner.png canceled.png tool.png calendar.png default.png confirm.png writeError.png unconfirmed.png unavailable.png loadError.png loading.png large.png large-end.png mixed.png sheet.png invalid.png all.png select.png menu.png

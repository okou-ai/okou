#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" catalog.png consent.png starting.png online.png active.png restricted.png restricted-zh.png large.png collapsed-zh.png sheet-zh.png collapsed.png reconnecting.png paused.png sheet.png settings.png returned.png offline.png

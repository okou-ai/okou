#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    01-cloud-browser-rollback.png \
    02-appearance-kept-locally.png \
    03-timezone-schedule-repair.png \
    04-timezone-repair-complete.png

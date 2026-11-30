#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" 01-schedule.png 02-schedule-modes.png 03-source-chat.png 04-service-events.png 05-integrations.png 06-once-and-legacy.png

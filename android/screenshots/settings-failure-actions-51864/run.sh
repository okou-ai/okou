#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    01-instructions-local-save-failure.png \
    02-workspace-preparation-failure.png \
    03-account-switch-failure.png \
    04-instructions-draft-clear-failure.png

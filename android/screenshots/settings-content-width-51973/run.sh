#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    regular-model-accounts.png regular-settings.png \
    narrow-model-accounts.png narrow-settings.png

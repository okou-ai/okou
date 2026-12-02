#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" first-send-rejected.png receipt-unconfirmed.png receipt-checking.png late-receipt-confirmed.png

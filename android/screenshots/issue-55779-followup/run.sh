#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" rejected.png revoked.png narrow.png queued.png sheet.png batch.png refused.png browser.png history.png inflight.png

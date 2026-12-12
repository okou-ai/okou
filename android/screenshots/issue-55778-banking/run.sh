#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" empty.png failed.png saved.png prefill.png active.png revoke-open.png expired.png card.png narrow.png duration.png compact.png paused.png resumed.png both.png reduced.png revoke-failed.png revoked.png after-expiry.png renewed.png

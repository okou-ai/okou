#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" saved.png failure.png updated.png review.png sent-large.png review-large.png unconfirmed.png resumed.png pending.png settled.png partial.png new-duration.png

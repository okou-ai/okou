#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" batch.png rows.png partial.png all.png expanded.png missing.png narrow-card.png narrow-batch.png narrow-detail.png short-detail.png retry-card.png retry-detail.png retry-restored.png return-card.png return-detail.png late-cards.png late-detail.png early-batch.png

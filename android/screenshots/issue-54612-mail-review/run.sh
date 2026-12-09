#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  mail-cards.png mail-detail.png mail-attachment.png mail-delete.png mail-deleted.png mail-send-unconfirmed.png \
  mail-send-rate-limited.png \
  mail-batch-large-light.png mail-detail-large-light.png mail-reconnect-large-dark.png \
  mail-attachment-replaced.png mail-delete-unconfirmed.png mail-outlook-delete-reconnect.png

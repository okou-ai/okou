#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  phone-existing.png phone-new.png phone-for-you.png \
  wide-existing.png wide-new.png wide-for-you.png \
  compact-existing.png compact-new.png compact-for-you.png

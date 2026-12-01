#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  linked-website-cover-phone.png linked-website-cover-return-phone.png \
  linked-website-cover-unavailable-phone.png linked-website-cover-wide-dark.png \
  linked-website-coverless-phone.png

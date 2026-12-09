#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  phone-home.png phone-search-ime.png phone-results.png phone-returned.png \
  wide-search.png compact-large-text-search.png

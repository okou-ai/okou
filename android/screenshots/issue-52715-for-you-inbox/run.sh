#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" inbox-phone.png inbox-wide.png inbox-wide-read.png inbox-narrow-large-text.png

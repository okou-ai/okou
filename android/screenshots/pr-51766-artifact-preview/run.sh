#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" mixed-reply-document.png website-cover-phone.png website-no-cover-phone.png website-cover-wide.png workspace-search-restored.png

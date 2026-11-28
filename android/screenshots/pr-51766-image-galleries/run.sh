#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" mixed-reply-middle.png user-attachment-group.png workspace-catalog-group.png chat-resources-group.png search-result-group.png search-restored.png

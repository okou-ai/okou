#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" workflow-800dp.png trigger-selection.png conversation-resources.png find-in-conversation.png composer-workflows.png

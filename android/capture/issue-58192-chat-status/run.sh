#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" inbox-menu.png status.png retry.png saved.png conversation-menu.png selected.png clearing.png cleared.png wide-inbox.png wide-error.png narrow-error.png narrow-saved.png large-open.png large-last.png large-error.png large-focused.png large-timeout.png

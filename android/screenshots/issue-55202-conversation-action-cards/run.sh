#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
images=()
for appearance in light dark light-320dp-200pct dark-320dp-200pct; do
  for view in remote-approval remote-authorization connector-authorization connector-permission \
    permission-panel permission-duration-menu cloud-browser codex-reset billing link-wallet; do
    images+=("$appearance-$view.png")
  done
done
bash android/scripts/capture-screenshot-scenario.sh "$scenario" "${images[@]}"

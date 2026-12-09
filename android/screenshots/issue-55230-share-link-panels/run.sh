#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
files=()
for mode in light dark; do
  for size in phone large-text; do
    prefix="$mode-$size"
    files+=(
      "$prefix-conversation-preview.png"
      "$prefix-conversation-link.png"
      "$prefix-conversation-access.png"
      "$prefix-artifact-link.png"
      "$prefix-artifact-access.png"
    )
    if [[ "$size" == large-text ]]; then
      files+=(
        "$prefix-conversation-options.png"
        "$prefix-conversation-messages.png"
        "$prefix-conversation-link-actions.png"
      )
    fi
  done
done
bash android/scripts/capture-screenshot-scenario.sh "$scenario" "${files[@]}"

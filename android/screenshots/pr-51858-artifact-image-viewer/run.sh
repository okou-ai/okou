#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    artifact-image-phone.png \
    artifact-files-phone.png \
    artifact-image-wide.png \
    artifact-image-expanded.png \
    linked-artifact-image-phone.png \
    artifact-image-search.png \
    artifact-image-chat-resources.png

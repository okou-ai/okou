#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
    01-existing-chat-sending.png 02-existing-chat-rejected.png \
    03-first-message-outside-projects.png 04-first-message-in-project.png \
    05-new-project-backoff.png 06-new-project-checking.png \
    07-new-project-confirmed.png 08-first-message-draft-restored.png \
    09-reduced-motion.png

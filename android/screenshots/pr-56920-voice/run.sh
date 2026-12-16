#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" voice-failed.png voice-retry.png voice-ready.png voice-mixed.png voice-sheet.png voice-skip.png voice-sent.png compact-failed.png compact-retry.png compact-ready.png compact-mixed.png compact-sheet.png compact-skip.png compact-sent.png voice-play.png voice-converting.png voice-transcript.png voice-deleted.png compact-converting.png compact-transcript.png compact-deleted.png

#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" empty.png hold.png text.png send.png draft.png tap.png typed.png keyboard.png sent.png long.png long-ime.png long-menu.png long-record.png long-draft.png long-insert.png mixed-files.png mixed-long.png mixed-ime.png mixed-menu.png mixed-record.png mixed-recorded.png mixed-one.png mixed-many.png mixed-many-ime.png mixed-sent.png compact-files.png compact-long.png compact-ime.png compact-recorded.png compact-one.png compact-many.png compact-many-ime.png failed-upload.png local-preview.png no-speech.png quota.png seconds-9.png seconds-11.png seconds-55.png timeout.png photo-voice.png photo-text.png

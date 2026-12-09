#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" browser-live-light.png browser-no-screenshot.png browser-stopped.png browser-authorization.png browser-read-failed.png browser-live-dark.png browser-narrow-large.png browser-compact.png

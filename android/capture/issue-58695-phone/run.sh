#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" catalog.png first.png online.png paused.png offline.png large.png wide.png removed.png refresh-failed.png relink.png relinked.png removed-online.png failed.png first-zh.png online-zh.png offline-zh.png offline-ko.png blocked.png in-app.png in-app-zh.png left-app.png cleanup.png

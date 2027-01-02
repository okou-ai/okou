#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" active.png history.png dark.png large.png previews.png previews-dark.png before.png warning.png loading.png failed.png failed-dark.png

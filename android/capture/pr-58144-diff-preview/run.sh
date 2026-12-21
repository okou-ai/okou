#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/run-capture-scenario.sh "$scenario_dir" reading.png directory.png jump.png large.png large-directory.png wide.png wide-directory.png

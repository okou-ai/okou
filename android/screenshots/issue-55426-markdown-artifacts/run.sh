#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" document-light.png document-dark.png diagram.png diagram-viewer.png diagram-return.png code-wide.png code-expanded.png document-rtl.png document-320dp-200pct.png paging-before.png paging-return.png reload-before.png reload-return.png linked-before.png linked-return.png linked-middle.png linked-start.png

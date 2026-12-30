#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
python3 "$here/compare.py" "$here" short-before.png short-after.png table-before.png table-after.png

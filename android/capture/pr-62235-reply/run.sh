#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
python3 "$here/compare.py" "$here" long-before.png long-after.png card-before.png card-after.png

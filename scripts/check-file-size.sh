#!/usr/bin/env bash
#
# Pre-commit hook to check file sizes
# Usage: check-file-size.sh [files...]
#
set -euo pipefail

# Allow override via environment variable
if [ "${ALLOW_LARGE_FILES:-}" = "1" ]; then
  echo "ALLOW_LARGE_FILES=1: Skipping file size check"
  exit 0
fi

# Check if any files provided
if [ $# -eq 0 ]; then
  exit 0
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec node "$SCRIPT_DIR/check-file-size.mjs" "$@"

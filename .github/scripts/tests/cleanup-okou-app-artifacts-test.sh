#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "$0")" && pwd)"
exec python3 -B "$script_dir/cleanup-okou-app-artifacts-test.py"

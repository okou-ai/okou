#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
PROXY_SCRIPT="${REPO_ROOT}/.github/actions/setup-r2-sccache/r2-sccache-proxy.py"
PROXY_CONTROL_FILE="${RUNNER_TEMP:-/tmp}/r2-sccache-proxy.json"

stop_proxy() {
  if [[ -f "$PROXY_CONTROL_FILE" && -f "$PROXY_SCRIPT" ]]; then
    sccache --stop-server >/dev/null 2>&1 || true
    python3 -I "$PROXY_SCRIPT" stop --control-file "$PROXY_CONTROL_FILE" || true
  fi
}
trap stop_proxy EXIT

human_stats=$(sccache --show-stats)
printf '%s\n' "$human_stats"
json_stats=$(sccache --show-stats --stats-format=json)
printf '%s\n' "$json_stats"

{
  printf '### sccache statistics\n\n~~~text\n%s\n~~~\n\n' "$human_stats"
  printf '~~~json\n%s\n~~~\n' "$json_stats"
} >> "$GITHUB_STEP_SUMMARY"

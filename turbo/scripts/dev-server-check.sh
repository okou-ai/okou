#!/bin/bash
# Dev server health check: verify SSL certs and port accessibility

PROJECT_ROOT=$(git rev-parse --show-toplevel 2>/dev/null)
if [ -z "$PROJECT_ROOT" ]; then
  echo "Error: Not in a git repository" >&2
  exit 1
fi

# --- Port check ---
check_port() {
  local label="$1"
  local url="$2"
  local authority="${url#*://}"
  if curl -f -k -s --connect-timeout 3 --max-time 10 --resolve "${authority%%/*}:127.0.0.1" "$url" > /dev/null 2>&1; then
    echo "$label | running"
  else
    echo "$label | not started"
  fi
}

if [[ "${1:-}" = "--web" ]]; then
  check_port "Web:      https://www.vm7.ai:8443" "https://www.vm7.ai:8443/"
fi
check_port "App:      https://app.vm7.ai:8443"  "https://app.vm7.ai:8443/"
check_port "API:      https://api.vm7.ai:8443"  "https://api.vm7.ai:8443/health"
check_port "Onboard:  https://app.vm7.ai:8443"  "https://app.vm7.ai:8443/onboarding"

# Only the full stack writes this file. It contains no CLI output or credentials.
cd "$PROJECT_ROOT/turbo" || exit 1
if [[ -f .dev-services.json ]]; then
  node --input-type=module <<'JS' || exit 1
import { readFileSync } from "node:fs";
const { pid, tunnel, ...services } = JSON.parse(readFileSync(".dev-services.json", "utf8"));
try {
  process.kill(pid, 0);
} catch {
  console.log("Full stack | stopped");
  process.exit(1);
}
console.log("Public API |", tunnel);
for (const [name, status] of Object.entries(services)) console.log(name, "|", status);
JS
  check_port "Pipe (Caddy)" "http://127.0.0.1:3043/healthz"
else
  echo "Pipe, webhook listeners and core cron jobs | start with pnpm dev:local --full"
fi

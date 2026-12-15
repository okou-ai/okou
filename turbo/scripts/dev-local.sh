#!/usr/bin/env bash
# Run the development origins without public tunnels or webhook relays.
set -euo pipefail
cd "$(dirname "$0")/.."
export OKOU_DEV_CERT="$PWD/../.certs/dcu.pem"
export OKOU_DEV_KEY="$PWD/../.certs/dcu-key.pem"

if [[ ! -r "$OKOU_DEV_CERT" || ! -r "$OKOU_DEV_KEY" ]]; then
  echo "Generate the host certificates with mkcert as described in CONTRIBUTING.md." >&2
  exit 1
fi

# Give each watcher its own process group so stopping one stops its children.
pids=()
start() {
  setsid "$@" &
  pids+=("$!")
}
stop() {
  for pid in "${pids[@]}"; do
    kill -TERM -- "-$pid" 2>/dev/null || true
  done
  wait
}
trap stop EXIT
trap 'exit 130' INT TERM

start caddy run --config packages/proxy/Caddyfile.local --adapter caddyfile
start pnpm -F api exec tsx watch --env-file="$PWD/apps/api/.env.local" src/server.ts
start env VITE_API_URL=https://api.vm7.ai:8443 pnpm -F @okouai/app dev
wait -n

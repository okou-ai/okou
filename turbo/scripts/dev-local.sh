#!/usr/bin/env bash
# Keep development private unless the caller opts into public callbacks.
set -euo pipefail
cd "$(dirname "$0")/.."
export OKOU_DEV_CERT="$PWD/../.certs/dcu.pem"
export OKOU_DEV_KEY="$PWD/../.certs/dcu-key.pem"

if [[ ! -r "$OKOU_DEV_CERT" || ! -r "$OKOU_DEV_KEY" ]]; then
  echo "Generate the host certificates with mkcert as described in CONTRIBUTING.md." >&2
  exit 1
fi

if [[ $# -gt 1 || ( $# -eq 1 && "$1" != "--full" ) ]]; then
  echo "Usage: pnpm dev:local [--full]" >&2
  exit 1
fi

caddyfile=packages/proxy/Caddyfile.local
# Older .env.local files predate the loopback default. Keep private runs off
# the deployed relay even before the first environment refresh.
export OKOU_PIPE_RELAY_URL=ws://127.0.0.1:8788
api=(pnpm -F api exec tsx watch --env-file="$PWD/apps/api/.env.local" src/server.ts)
if [[ ${1:-} == --full ]]; then
  # Use the same machine-specific hostname as scripts/dev-runner.sh.
  hostname=$(node --env-file=apps/api/.env.local -e '
    const { readFileSync } = require("node:fs");
    const { parseEnv } = require("node:util");
    const runner = parseEnv(readFileSync("../scripts/.env.local", "utf8"));
    const { RUNNER_DEFAULT_GROUP: group, OFFICIAL_RUNNER_SECRET: secret } = process.env;
    const name = /^vm0\/local-([a-z0-9-]+)$/.exec(group)?.[1];
    if (!name || group !== runner.RUNNER_DEFAULT_GROUP ||
        !secret || secret.length !== 64 || /^0+$/.test(secret) ||
        secret !== runner.OFFICIAL_RUNNER_SECRET) {
      console.error("Check the local Runner group and secret in both .env.local files or run scripts/sync-env.sh.");
      process.exit(1);
    }
    console.log("tunnel-" + name + "-www.vm7.ai");
  ')
  caddyfile=packages/proxy/Caddyfile.full
  api=(env TUNNEL_HOSTNAME="$hostname" pnpm -F api dev)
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

start caddy run --config "$caddyfile" --adapter caddyfile
start "${api[@]}"
start env VITE_API_URL=https://api.vm7.ai:8443 pnpm -F @okouai/app dev
wait -n

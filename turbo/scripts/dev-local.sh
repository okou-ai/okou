#!/usr/bin/env bash
# Start the full development stack: Caddy, the App, and the API with its public
# tunnel, webhook listeners, local Pipe relay and core cron jobs.
set -euo pipefail
cd "$(dirname "$0")/.."
export OKOU_DEV_CERT="$PWD/../.certs/dcu.pem"
export OKOU_DEV_KEY="$PWD/../.certs/dcu-key.pem"

if [[ ! -r "$OKOU_DEV_CERT" || ! -r "$OKOU_DEV_KEY" ]]; then
  echo "Generate the host certificates with mkcert as described in CONTRIBUTING.md." >&2
  exit 1
fi

if [[ $# -gt 0 ]]; then
  echo "Usage: pnpm dev" >&2
  exit 1
fi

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

start caddy run --config packages/proxy/Caddyfile.full --adapter caddyfile
start env TUNNEL_HOSTNAME="$hostname" pnpm -F api dev
start pnpm -F @okouai/app dev
wait -n

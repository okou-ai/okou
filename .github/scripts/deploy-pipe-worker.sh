#!/usr/bin/env bash
# Deploy @okouai/pipe-worker to Cloudflare with its HKDF-derived PIPE_SIGNING_SECRET.
#
# Usage: .github/scripts/deploy-pipe-worker.sh <test|preview|production>
# Required environment:
#   CLOUDFLARE_API_TOKEN       Cloudflare API token with Workers Scripts/Routes Write
#   CLOUDFLARE_ACCOUNT_ID      Cloudflare account ID
#   SECRETS_ENCRYPTION_KEY     64-character hex master key used to derive okou-pipe-signing-v1
# Optional environment:
#   CF_PIPE_LOGS_DESTINATION   Preconfigured Cloudflare Workers Observability Logs
#                              destination slug (e.g. okou-pipe-prod-logs for Axiom)
set -euo pipefail

if (($# != 1)) || [[ "$1" != test && "$1" != preview && "$1" != production ]]; then
  echo "Usage: $0 <test|preview|production>" >&2
  exit 2
fi
pipe_environment=$1

: "${CLOUDFLARE_API_TOKEN:?CF_API_WORKER_DEPLOY_API_TOKEN secret is required}"
: "${CLOUDFLARE_ACCOUNT_ID:?CF_ACCOUNT_ID variable is required}"
: "${SECRETS_ENCRYPTION_KEY:?SECRETS_ENCRYPTION_KEY secret is required}"

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
preview_name=""
if [[ "$pipe_environment" == preview ]]; then
  : "${API_ENV_FILE:?API preview environment file is required}"
  if [[ ! -f "$API_ENV_FILE" || ! "${CF_WORKERS_SUBDOMAIN:-}" =~ ^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$ ]]; then
    echo "Invalid API preview environment file or Workers subdomain" >&2
    exit 2
  fi
  # Check the PR state inside the same concurrency group as closed-PR cleanup.
  preview_name="$(node "$repo_root/.github/scripts/api-worker-preview.cjs" pipe-name)"
  unset GH_TOKEN
  pipe_environment="test"
fi

umask 077
pipe_secrets="$(mktemp)"
pipe_config=""
cleanup() {
  rm -f "$pipe_secrets"
  if [[ -n "$pipe_config" ]]; then
    rm -f "$pipe_config"
  fi
}
trap cleanup EXIT

PIPE_SECRETS_FILE="$pipe_secrets" node --input-type=module <<'JS'
import { hkdfSync } from "node:crypto";
import { writeFileSync } from "node:fs";

const raw = process.env.SECRETS_ENCRYPTION_KEY ?? "";
if (!/^[0-9a-f]{64}$/i.test(raw)) {
  throw new Error("SECRETS_ENCRYPTION_KEY must be 64 hexadecimal characters");
}
const derived = Buffer.from(
  hkdfSync("sha256", Buffer.from(raw, "hex"), "", "okou-pipe-signing-v1", 32),
).toString("hex");
writeFileSync(
  process.env.PIPE_SECRETS_FILE,
  JSON.stringify({ PIPE_SIGNING_SECRET: derived }),
  { mode: 0o600 },
);
JS
unset SECRETS_ENCRYPTION_KEY

deploy_args=(
  --filter @okouai/pipe-worker
  exec wrangler deploy
  --env "$pipe_environment"
)

if [[ -n "$preview_name" ]]; then
  deploy_args+=(--name "$preview_name")
fi

logs_destination="${CF_PIPE_LOGS_DESTINATION:-}"
if [[ -n "$logs_destination" ]]; then
  if [[ ! "$logs_destination" =~ ^[A-Za-z0-9_-]{1,128}$ ]]; then
    echo "CF_PIPE_LOGS_DESTINATION must match ^[A-Za-z0-9_-]{1,128}$" >&2
    exit 2
  fi
  pipe_worker_dir="$repo_root/turbo/apps/pipe-worker"
  pipe_config="$(mktemp "$pipe_worker_dir/.wrangler-deploy-XXXXXX.json")"
  PIPE_WRANGLER_SRC="$pipe_worker_dir/wrangler.jsonc" \
    PIPE_WRANGLER_OUT="$pipe_config" \
    PIPE_LOGS_DESTINATION="$logs_destination" \
    node --input-type=module <<'JS'
import { readFileSync, writeFileSync } from "node:fs";

const raw = readFileSync(process.env.PIPE_WRANGLER_SRC, "utf8");
// Strip trailing commas before closing brackets/braces for JSONC compatibility.
const normalized = raw.replaceAll(/,\s*([\]}])/g, "$1");
const config = JSON.parse(normalized);
const observability = config.observability ?? {};
const logs = observability.logs ?? {};
config.observability = {
  ...observability,
  enabled: true,
  redact_query_string: true,
  logs: {
    ...logs,
    enabled: true,
    invocation_logs: true,
    persist: true,
    head_sampling_rate: 1,
    destinations: [process.env.PIPE_LOGS_DESTINATION],
  },
};
writeFileSync(process.env.PIPE_WRANGLER_OUT, JSON.stringify(config, null, 2), {
  mode: 0o600,
});
JS
  deploy_args+=(--config "$pipe_config")
fi

deploy_args+=(--secrets-file "$pipe_secrets")

cd "$repo_root/turbo"
pnpm "${deploy_args[@]}"

if [[ -n "$preview_name" ]]; then
  host="$preview_name.$CF_WORKERS_SUBDOMAIN.workers.dev"
  curl -fsS --retry 5 --retry-delay 2 --retry-all-errors --max-time 10 \
    "https://$host/healthz" | grep -qx ok
  echo "OKOU_PIPE_RELAY_URL=wss://$host" >> "$API_ENV_FILE"
  echo "Preview pipe Worker ready at wss://$host"
fi

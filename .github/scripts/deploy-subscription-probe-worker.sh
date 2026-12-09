#!/usr/bin/env bash
# Deploy or clean up @okouai/subscription-probe-worker on Cloudflare Containers
# with its HKDF-derived SUBSCRIPTION_PROBE_SECRET.
#
# Usage:
#   .github/scripts/deploy-subscription-probe-worker.sh <test|production>
#   .github/scripts/deploy-subscription-probe-worker.sh preview <job-ref>
#   .github/scripts/deploy-subscription-probe-worker.sh cleanup <job-ref>
#
# Required environment (deploy/preview):
#   CLOUDFLARE_API_TOKEN       Cloudflare API token with Workers + Containers Write
#   CLOUDFLARE_ACCOUNT_ID      Cloudflare account ID
#   SECRETS_ENCRYPTION_KEY     64-character hex master key used to derive okou-subscription-probe-v1
# Required environment (cleanup):
#   CLOUDFLARE_API_TOKEN
#   CLOUDFLARE_ACCOUNT_ID
# Optional environment:
#   CF_SUBSCRIPTION_PROBE_LOGS_DESTINATION
#                              Preconfigured Cloudflare Workers Observability Logs destination slug
set -euo pipefail

mode="${1:-}"
job_ref="${2:-}"

case "$mode" in
  test | production)
    if (($# != 1)); then
      echo "Usage: $0 <test|production>" >&2
      exit 2
    fi
    ;;
  preview | cleanup)
    if (($# != 2)) || [[ ! "$job_ref" =~ ^[a-z0-9][a-z0-9-]{0,40}$ ]]; then
      echo "Usage: $0 $mode <job-ref>" >&2
      exit 2
    fi
    ;;
  *)
    echo "Usage: $0 <test|production|preview <job-ref>|cleanup <job-ref>>" >&2
    exit 2
    ;;
esac

: "${CLOUDFLARE_API_TOKEN:?CF_API_WORKER_DEPLOY_API_TOKEN secret is required}"
: "${CLOUDFLARE_ACCOUNT_ID:?CF_ACCOUNT_ID variable is required}"

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
worker_dir="$repo_root/turbo/apps/subscription-probe-worker"

if [[ "$mode" == "cleanup" ]]; then
  preview_name="okou-subscription-probe-${job_ref}"
  cd "$repo_root/turbo"
  output="$(pnpm --filter @okouai/subscription-probe-worker exec wrangler delete --name "$preview_name" --force 2>&1)" || {
    if printf '%s' "$output" | grep -qiE 'not found|could not find|does not exist|10007'; then
      echo "Preview worker ${preview_name} does not exist; nothing to clean up."
      exit 0
    fi
    printf '%s\n' "$output" >&2
    exit 1
  }
  printf '%s\n' "$output"
  exit 0
fi

: "${SECRETS_ENCRYPTION_KEY:?SECRETS_ENCRYPTION_KEY secret is required}"

umask 077
probe_secrets="$(mktemp)"
probe_config=""
cleanup() {
  rm -f "$probe_secrets"
  if [[ -n "$probe_config" ]]; then
    rm -f "$probe_config"
  fi
}
trap cleanup EXIT

PROBE_SECRETS_FILE="$probe_secrets" node --input-type=module <<'JS'
import { hkdfSync } from "node:crypto";
import { writeFileSync } from "node:fs";

const raw = process.env.SECRETS_ENCRYPTION_KEY ?? "";
if (!/^[0-9a-f]{64}$/i.test(raw)) {
  throw new Error("SECRETS_ENCRYPTION_KEY must be 64 hexadecimal characters");
}
const derived = Buffer.from(
  hkdfSync(
    "sha256",
    Buffer.from(raw, "hex"),
    "",
    "okou-subscription-probe-v1",
    32,
  ),
).toString("hex");
writeFileSync(
  process.env.PROBE_SECRETS_FILE,
  JSON.stringify({ SUBSCRIPTION_PROBE_SECRET: derived }),
  { mode: 0o600 },
);
JS
unset SECRETS_ENCRYPTION_KEY

logs_destination="${CF_SUBSCRIPTION_PROBE_LOGS_DESTINATION:-}"
if [[ -n "$logs_destination" && ! "$logs_destination" =~ ^[A-Za-z0-9_-]{1,128}$ ]]; then
  echo "CF_SUBSCRIPTION_PROBE_LOGS_DESTINATION must match ^[A-Za-z0-9_-]{1,128}$" >&2
  exit 2
fi

deploy_args=(
  --filter @okouai/subscription-probe-worker
  exec wrangler deploy
)

if [[ "$mode" == "preview" ]]; then
  preview_name="okou-subscription-probe-${job_ref}"
  probe_config="$(mktemp "$worker_dir/.wrangler-preview-XXXXXX.json")"
  PROBE_WRANGLER_SRC="$worker_dir/wrangler.jsonc" \
    PROBE_WRANGLER_OUT="$probe_config" \
    PROBE_PREVIEW_NAME="$preview_name" \
    PROBE_LOGS_DESTINATION="$logs_destination" \
    node --input-type=module <<'JS'
import { readFileSync, writeFileSync } from "node:fs";

const raw = readFileSync(process.env.PROBE_WRANGLER_SRC, "utf8");
const normalized = raw.replaceAll(/,\s*([\]}])/g, "$1");
const base = JSON.parse(normalized);
const testEnv = base.env?.test ?? {};
const previewConfig = {
  name: process.env.PROBE_PREVIEW_NAME,
  main: base.main,
  compatibility_date: base.compatibility_date,
  workers_dev: true,
  preview_urls: false,
  observability: base.observability,
  migrations: base.migrations,
  durable_objects: testEnv.durable_objects,
  containers: (testEnv.containers ?? []).map((container) => {
    return { ...container, max_instances: 2 };
  }),
};
if (process.env.PROBE_LOGS_DESTINATION) {
  previewConfig.observability = {
    ...(previewConfig.observability ?? {}),
    enabled: true,
    redact_query_string: true,
    logs: {
      ...(previewConfig.observability?.logs ?? {}),
      enabled: true,
      invocation_logs: true,
      persist: true,
      head_sampling_rate: 1,
      destinations: [process.env.PROBE_LOGS_DESTINATION],
    },
  };
}
writeFileSync(
  process.env.PROBE_WRANGLER_OUT,
  JSON.stringify(previewConfig, null, 2),
  { mode: 0o600 },
);
JS
  deploy_args+=(--config "$probe_config")
else
  deploy_args+=(--env "$mode")
  if [[ -n "$logs_destination" ]]; then
    probe_config="$(mktemp "$worker_dir/.wrangler-deploy-XXXXXX.json")"
    PROBE_WRANGLER_SRC="$worker_dir/wrangler.jsonc" \
      PROBE_WRANGLER_OUT="$probe_config" \
      PROBE_LOGS_DESTINATION="$logs_destination" \
      node --input-type=module <<'JS'
import { readFileSync, writeFileSync } from "node:fs";

const raw = readFileSync(process.env.PROBE_WRANGLER_SRC, "utf8");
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
    destinations: [process.env.PROBE_LOGS_DESTINATION],
  },
};
writeFileSync(
  process.env.PROBE_WRANGLER_OUT,
  JSON.stringify(config, null, 2),
  { mode: 0o600 },
);
JS
    deploy_args+=(--config "$probe_config")
  fi
fi

deploy_args+=(--secrets-file "$probe_secrets")

cd "$repo_root/turbo"
deploy_output="$(pnpm "${deploy_args[@]}" 2>&1)"
printf '%s\n' "$deploy_output"

if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
  if [[ "$mode" == "production" ]]; then
    worker_url="https://subscription-probe.okou.site"
  else
    worker_url="$(printf '%s\n' "$deploy_output" | grep -Eo 'https://[a-zA-Z0-9._-]+\.workers\.dev' | head -n 1 || true)"
  fi
  if [[ -n "$worker_url" ]]; then
    echo "worker-url=${worker_url}" >> "$GITHUB_OUTPUT"
  fi
fi

#!/usr/bin/env bash
# Deploy @okouai/pipe-worker to Cloudflare with its HKDF-derived PIPE_SIGNING_SECRET.
#
# Usage: .github/scripts/deploy-pipe-worker.sh <test|preview|production>
# Required environment:
#   CLOUDFLARE_API_TOKEN       Cloudflare API token with Workers Scripts/Routes Write
#   CLOUDFLARE_ACCOUNT_ID      Cloudflare account ID
#   SECRETS_ENCRYPTION_KEY     64-character hex master key used to derive okou-pipe-signing-v1
# Preview requires API_ENV_FILE and CF_WORKERS_SUBDOMAIN plus the pipe-name
# inputs in api-worker-preview.cjs. Append the relay URL only after readiness.
# Optional environment:
#   CF_PIPE_LOGS_DESTINATION   Preconfigured Cloudflare Workers Observability Logs
#                              destination slug (e.g. okou-pipe-prod-logs for Axiom)
#   IROH_RELAY_IMAGE_URI       Pre-pushed Cloudflare Container registry URI
#                              (registry.cloudflare.com/<account>/<image>:<tag>)
#   RELEASE_COMMIT_SHA         40-char lowercase SHA used as Wrangler --tag in production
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
health_body=""
tmp_api_env=""
cleanup() {
  rm -f "$pipe_secrets"
  if [[ -n "$pipe_config" ]]; then
    rm -f "$pipe_config"
  fi
  if [[ -n "$health_body" ]]; then
    rm -f "$health_body"
  fi
  if [[ -n "$tmp_api_env" ]]; then
    rm -f "$tmp_api_env"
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
  host="$preview_name.$CF_WORKERS_SUBDOMAIN.workers.dev"
  deploy_args+=(
    --name "$preview_name"
    --var "IROH_RELAY_ENABLED:true"
    --var "IROH_RELAY_CANONICAL_URLS:https://$host/"
  )
fi

release_sha="${RELEASE_COMMIT_SHA:-}"
if [[ "$pipe_environment" == production && -n "$release_sha" ]]; then
  if [[ ! "$release_sha" =~ ^[0-9a-f]{40}$ ]]; then
    echo "RELEASE_COMMIT_SHA must be a 40-character lowercase hex SHA" >&2
    exit 2
  fi
  deploy_args+=(--tag "$release_sha")
fi

logs_destination="${CF_PIPE_LOGS_DESTINATION:-}"
if [[ -n "$logs_destination" && ! "$logs_destination" =~ ^[A-Za-z0-9_-]{1,128}$ ]]; then
  echo "CF_PIPE_LOGS_DESTINATION must match ^[A-Za-z0-9_-]{1,128}$" >&2
  exit 2
fi

iroh_relay_image_uri="${IROH_RELAY_IMAGE_URI:-}"
if [[ -n "$iroh_relay_image_uri" && ! "$iroh_relay_image_uri" =~ ^registry\.cloudflare\.com/[a-f0-9]{32}/[a-z0-9][a-z0-9._/-]*:[A-Za-z0-9._-]+$ ]]; then
  echo "IROH_RELAY_IMAGE_URI must be a Cloudflare Container registry URI" >&2
  exit 2
fi

if [[ -n "$preview_name" || -n "$logs_destination" || -n "$iroh_relay_image_uri" ]]; then
  pipe_worker_dir="$repo_root/turbo/apps/pipe-worker"
  pipe_config="$(mktemp "$pipe_worker_dir/.wrangler-deploy-XXXXXX.json")"
  PIPE_WRANGLER_SRC="$pipe_worker_dir/wrangler.jsonc" \
    PIPE_WRANGLER_OUT="$pipe_config" \
    PIPE_WRANGLER_ENV="$pipe_environment" \
    PIPE_PREVIEW_NAME="$preview_name" \
    PIPE_LOGS_DESTINATION="$logs_destination" \
    PIPE_IROH_RELAY_IMAGE_URI="$iroh_relay_image_uri" \
    node --input-type=module <<'JS'
import { readFileSync, writeFileSync } from "node:fs";

const raw = readFileSync(process.env.PIPE_WRANGLER_SRC, "utf8");
// Strip trailing commas before closing brackets/braces for JSONC compatibility.
const normalized = raw.replaceAll(/,\s*([\]}])/g, "$1");
const config = JSON.parse(normalized);

const envName = process.env.PIPE_WRANGLER_ENV;
const envConfig = config.env?.[envName];
if (!envConfig || !Array.isArray(envConfig.containers) || envConfig.containers.length === 0) {
  throw new Error(`Missing env.${envName}.containers in pipe-worker wrangler.jsonc`);
}

const previewName = process.env.PIPE_PREVIEW_NAME;
if (previewName) {
  // Cloudflare Containers binds one Container app per Durable Object namespace,
  // so every PR / staging preview Worker must own a distinct Container app name.
  envConfig.containers[0] = {
    ...envConfig.containers[0],
    name: `${previewName}-iroh-relay`,
  };
}

const imageUri = process.env.PIPE_IROH_RELAY_IMAGE_URI;
if (imageUri) {
  envConfig.containers[0] = {
    ...envConfig.containers[0],
    image: imageUri,
  };
}

const logsDestination = process.env.PIPE_LOGS_DESTINATION;
if (logsDestination) {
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
      destinations: [logsDestination],
    },
  };
}

writeFileSync(process.env.PIPE_WRANGLER_OUT, JSON.stringify(config, null, 2), {
  mode: 0o600,
});
JS
  deploy_args+=(--config "$pipe_config")
fi

deploy_args+=(--secrets-file "$pipe_secrets")

cd "$repo_root/turbo"
pnpm "${deploy_args[@]}"

wait_for_preview_pipe() {
  # A newly deployed workers.dev host can still return 404 after Wrangler exits.
  local deadline=$((SECONDS + 120)) max_attempts=24 interval=5
  local attempt remaining status
  health_body="$(mktemp)"
  for ((attempt = 1; attempt <= max_attempts; attempt++)); do
    remaining=$((deadline - SECONDS))
    ((remaining > 0)) || break
    if status=$(curl -q -sS --max-time "$((remaining < 10 ? remaining : 10))" \
      --output "$health_body" --write-out '%{http_code}' "$1"); then
      if [[ "$status" == 200 ]] && cmp -s "$health_body" <(printf ok); then
        return 0
      fi
      echo "Preview pipe Worker not ready (HTTP $status, attempt $attempt)" >&2
      case "$status" in
        404|408|429|5??) ;;
        *) return 1 ;;
      esac
    else
      # Retry connection and transfer failures, but fail on local errors or bad certificates.
      case $? in
        6|7|16|18|28|35|52|55|56|92) ;;
        *) return 1 ;;
      esac
    fi
    ((attempt < max_attempts && SECONDS + interval < deadline)) || break
    sleep "$interval"
  done
  echo "Preview pipe Worker did not become ready at $1" >&2
  return 1
}

verify_preview_iroh_relay() {
  local base_url="$1"
  local deadline=$((SECONDS + 90)) max_attempts=18 interval=5
  local attempt remaining status ping_ok=0
  for ((attempt = 1; attempt <= max_attempts; attempt++)); do
    remaining=$((deadline - SECONDS))
    ((remaining > 0)) || break
    if status=$(curl -q -sS --max-time "$((remaining < 15 ? remaining : 15))" \
      --output "$health_body" --write-out '%{http_code}' "$base_url/ping"); then
      if [[ "$status" == 200 ]] && cmp -s "$health_body" <(printf ok); then
        ping_ok=1
        break
      fi
      echo "Preview iroh-relay /ping not ready (HTTP $status, attempt $attempt)" >&2
      case "$status" in
        404|408|429|5??) ;;
        *) return 1 ;;
      esac
    else
      case $? in
        6|7|16|18|28|35|52|55|56|92) ;;
        *) return 1 ;;
      esac
    fi
    ((attempt < max_attempts && SECONDS + interval < deadline)) || break
    sleep "$interval"
  done
  if ((ping_ok != 1)); then
    echo "Preview iroh-relay /ping did not become ready at $base_url/ping" >&2
    return 1
  fi

  if ! status=$(curl -q -sS --max-time 10 -H 'X-Iroh-Challenge: preview-smoke' \
    --output "$health_body" --write-out '%{http_code}' "$base_url/generate_204"); then
    echo "Preview iroh-relay /generate_204 failed" >&2
    return 1
  fi
  if [[ "$status" != 204 ]]; then
    echo "Preview iroh-relay /generate_204 expected HTTP 204, got $status" >&2
    return 1
  fi

  if ! status=$(curl -q -sS --max-time 10 --output "$health_body" --write-out '%{http_code}' \
    "$base_url/relay"); then
    echo "Preview iroh-relay /relay probe failed" >&2
    return 1
  fi
  if [[ "$status" != 426 ]]; then
    echo "Preview iroh-relay /relay expected HTTP 426 Upgrade Required on plain GET, got $status" >&2
    return 1
  fi
}

if [[ -n "$preview_name" ]]; then
  host="$preview_name.$CF_WORKERS_SUBDOMAIN.workers.dev"
  wait_for_preview_pipe "https://$host/healthz"
  verify_preview_iroh_relay "https://$host"
  echo "OKOU_PIPE_RELAY_URL=wss://$host" >> "$API_ENV_FILE"
  if grep -q '^OKOU_IROH_RELAY_URLS=' "$API_ENV_FILE"; then
    tmp_api_env="$(mktemp)"
    grep -v '^OKOU_IROH_RELAY_URLS=' "$API_ENV_FILE" > "$tmp_api_env" || true
    printf 'OKOU_IROH_RELAY_URLS=https://%s\n' "$host" >> "$tmp_api_env"
    mv "$tmp_api_env" "$API_ENV_FILE"
    tmp_api_env=""
  else
    echo "OKOU_IROH_RELAY_URLS=https://$host" >> "$API_ENV_FILE"
  fi
  echo "Preview pipe Worker ready at wss://$host (iroh-relay: https://$host)"
fi

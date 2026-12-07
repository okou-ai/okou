#!/usr/bin/env bash
# Deploy @okouai/pipe-worker to Cloudflare with its HKDF-derived PIPE_SIGNING_SECRET.
#
# Usage: .github/scripts/deploy-pipe-worker.sh <test|production>
# Required environment:
#   CLOUDFLARE_API_TOKEN    Cloudflare API token with Workers Scripts/Routes Write
#   CLOUDFLARE_ACCOUNT_ID   Cloudflare account ID
#   SECRETS_ENCRYPTION_KEY  64-character hex master key used to derive okou-pipe-signing-v1
set -euo pipefail

if (($# != 1)) || [[ "$1" != test && "$1" != production ]]; then
  echo "Usage: $0 <test|production>" >&2
  exit 2
fi
pipe_environment=$1

: "${CLOUDFLARE_API_TOKEN:?CF_API_WORKER_DEPLOY_API_TOKEN secret is required}"
: "${CLOUDFLARE_ACCOUNT_ID:?CF_ACCOUNT_ID variable is required}"
: "${SECRETS_ENCRYPTION_KEY:?SECRETS_ENCRYPTION_KEY secret is required}"

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
umask 077
pipe_secrets="$(mktemp)"
trap 'rm -f "$pipe_secrets"' EXIT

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

cd "$repo_root/turbo"
pnpm --filter @okouai/pipe-worker exec wrangler deploy \
  --env "$pipe_environment" \
  --secrets-file "$pipe_secrets"

#!/usr/bin/env bash
set -euo pipefail

repo="$(cd "$(dirname "$0")/../../.." && pwd)"
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
mkdir -p "$root"/{bin,.certs,scripts,turbo/apps/api,turbo/scripts}
cp "$repo/turbo/scripts/dev-local.sh" "$root/turbo/scripts/"
cp "$repo/scripts/"{sync-env.sh,sync-api-env.mjs} "$root/scripts/"
cd "$root"
touch .certs/dcu.pem .certs/dcu-key.pem
export PATH="$root/bin:$PATH"
unset RUNNER_DEFAULT_GROUP OFFICIAL_RUNNER_SECRET TUNNEL_HOSTNAME

# Exercise the startup choices without opening ports or running public relays.
cat >bin/setsid <<'STUB'
#!/usr/bin/env bash
echo "$*" >>"$START_LOG"
STUB
chmod +x bin/setsid
export START_LOG="$root/started"
bash turbo/scripts/dev-local.sh
grep -Fqx "caddy run --config packages/proxy/Caddyfile.local --adapter caddyfile" "$START_LOG"
grep -q '^pnpm -F api exec tsx watch ' "$START_LOG"
grep -Fqx "pnpm -F @okouai/app dev" "$START_LOG"

# Simulate template injection in a checkout with a fresh development identity.
cat >bin/op <<'STUB'
#!/usr/bin/env bash
set -eu
case "$1" in
  inject)
    if [[ "$2" == "-i" ]]; then cat "$3"; else cp "$4" "$6"; fi
    ;;
  read) touch "$4" ;;
  *) exit 1 ;;
esac
STUB
printf '#!/usr/bin/env bash\necho test@okou.ai\n' >bin/git
printf '#!/usr/bin/env bash\necho vm0\n' >scripts/cn.sh
chmod +x bin/{op,git} scripts/cn.sh
printf 'OFFICIAL_RUNNER_SECRET=%064d\n' 0 >scripts/.env.local.tpl
cp scripts/.env.local.tpl turbo/apps/api/.env.local.tpl
cat >>turbo/apps/api/.env.local.tpl <<'ENV'
CLERK_WEBHOOK_SIGNING_SECRET=shared
R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID=
R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY=
OKOU_BROWSER_USE_API_KEY=provider
OKOU_BROWSER_USE_EXTENSION_ID=
ENV
mkdir -p .github/scripts/release
cat >.github/scripts/release/resolve-browser-extension.mjs <<'JS'
if (process.env.OKOU_BROWSER_USE_API_KEY !== "provider") process.exit(1);
console.log("aa8b4877-7ada-4489-9319-993977f930b6");
JS
cat >turbo/apps/api/.env.dev.local <<'ENV'
CLERK_WEBHOOK_SIGNING_SECRET=whsec_local
R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID=private-id
R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY=private-secret
ENV
bash scripts/sync-env.sh >/dev/null
cp scripts/.env.local first-sync
bash scripts/sync-env.sh >/dev/null
cmp first-sync scripts/.env.local
grep -Fxq 'CLERK_WEBHOOK_SIGNING_SECRET=whsec_local' turbo/apps/api/.env.local
grep -Fxq 'R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID=private-id' turbo/apps/api/.env.local
grep -Fxq 'R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY=private-secret' turbo/apps/api/.env.local
grep -Fxq 'OKOU_BROWSER_USE_EXTENSION_ID=aa8b4877-7ada-4489-9319-993977f930b6' turbo/apps/api/.env.local

# Pinning a development extension must avoid a provider lookup.
echo 'OKOU_BROWSER_USE_EXTENSION_ID=48e605af-3376-47dd-8a8a-a05341902517' >>turbo/apps/api/.env.dev.local
bash scripts/sync-env.sh >/dev/null
grep -Fxq 'OKOU_BROWSER_USE_EXTENSION_ID=48e605af-3376-47dd-8a8a-a05341902517' turbo/apps/api/.env.local

export START_LOG="$root/full"
bash turbo/scripts/dev-local.sh --full
grep -Fqx "caddy run --config packages/proxy/Caddyfile.full --adapter caddyfile" "$START_LOG"
grep -Fqx "env TUNNEL_HOSTNAME=tunnel-test-vm0-www.vm7.ai pnpm -F api dev" "$START_LOG"

export START_LOG="$root/invalid-secret"
cp turbo/apps/api/.env.local.tpl turbo/apps/api/.env.local
echo "RUNNER_DEFAULT_GROUP=vm0/local-test-vm0" >>turbo/apps/api/.env.local
if bash turbo/scripts/dev-local.sh --full 2>/dev/null || [[ -e "$START_LOG" ]]; then
  echo "Mismatched Runner secrets must fail before opening the tunnel" >&2
  exit 1
fi

export START_LOG="$root/mismatched"
cp first-sync turbo/apps/api/.env.local
sed -i 's/local-test-vm0/local-other-vm0/' turbo/apps/api/.env.local
if bash turbo/scripts/dev-local.sh --full 2>/dev/null || [[ -e "$START_LOG" ]]; then
  echo "Mismatched runner groups must fail before opening the tunnel" >&2
  exit 1
fi
echo "dev-local-test: ok"

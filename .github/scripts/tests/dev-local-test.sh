#!/usr/bin/env bash
set -euo pipefail

repo="$(cd "$(dirname "$0")/../../.." && pwd)"
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
mkdir -p "$root"/{bin,.certs,scripts,turbo/apps/api,turbo/scripts}
cp "$repo/turbo/scripts/dev-local.sh" "$root/turbo/scripts/"
cp "$repo/scripts/sync-env.sh" "$root/scripts/"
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

# Simulate template injection in a checkout with a fresh development identity.
cat >bin/op <<'STUB'
#!/usr/bin/env bash
set -eu
case "$1" in
  inject) cp "$4" "$6" ;;
  read) touch "$4" ;;
  *) exit 1 ;;
esac
STUB
printf '#!/usr/bin/env bash\necho test@okou.ai\n' >bin/git
printf '#!/usr/bin/env bash\necho vm0\n' >scripts/cn.sh
chmod +x bin/{op,git} scripts/cn.sh
printf 'OFFICIAL_RUNNER_SECRET=%064d\n' 0 >scripts/.env.local.tpl
cp scripts/.env.local.tpl turbo/apps/api/.env.local.tpl
bash scripts/sync-env.sh >/dev/null
cp scripts/.env.local first-sync
bash scripts/sync-env.sh >/dev/null
cmp first-sync scripts/.env.local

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

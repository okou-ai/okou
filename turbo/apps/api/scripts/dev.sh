#!/bin/bash
# Start the API dev server with a public tunnel URL for external callbacks.

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
API_APP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../.." && pwd)"
TUNNEL_URL_FILE="$REPO_ROOT/turbo/.dev-tunnel-url"
TUNNEL_SCRIPT="$REPO_ROOT/scripts/tunnel.sh"
TUNNEL_PORT=3043
TUNNEL_PIDFILE="/tmp/cloudflared-${TUNNEL_PORT}.pid"
LEGACY_API_TUNNEL_PIDFILE="/tmp/cloudflared-3001.pid"

kill_stale() {
  local pidfile="$1"
  local pid

  pid="$(cat "$pidfile" 2>/dev/null || true)"
  if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
    kill "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
  fi

  rm -f "$pidfile"
}

cleanup() {
  if [[ "${API_KEEP_TUNNEL_ON_EXIT:-}" != "1" ]]; then
    kill_stale "$TUNNEL_PIDFILE"
    kill_stale "$LEGACY_API_TUNNEL_PIDFILE"
  fi
}
trap cleanup EXIT INT TERM

default_tunnel_hostname() {
  local service="$1"
  local email domain username machine_hostname

  email="$(git -C "$REPO_ROOT" config user.email 2>/dev/null || true)"
  domain="${email##*@}"
  if [[ "$domain" != "okou.ai" ]]; then
    return 0
  fi

  username="${email%%@*}"
  machine_hostname="$(bash "$REPO_ROOT/scripts/cn.sh")"
  printf "tunnel-%s-%s-%s.vm7.ai\n" "$username" "$machine_hostname" "$service"
}

default_api_tunnel_hostname() {
  default_tunnel_hostname "www"
}

start_api_tunnel() {
  local tunnel_hostname tunnel_url

  if [[ ! -x "$TUNNEL_SCRIPT" ]]; then
    echo "Error: tunnel script is not executable at $TUNNEL_SCRIPT" >&2
    exit 1
  fi

  tunnel_hostname="${TUNNEL_HOSTNAME:-${API_TUNNEL_HOSTNAME:-}}"
  if [[ -z "$tunnel_hostname" ]]; then
    tunnel_hostname="$(default_api_tunnel_hostname)"
  fi

  if [[ -n "$tunnel_hostname" ]]; then
    tunnel_url="$(TUNNEL_HOSTNAME="$tunnel_hostname" "$TUNNEL_SCRIPT" "$TUNNEL_PORT")"
  else
    tunnel_url="$("$TUNNEL_SCRIPT" "$TUNNEL_PORT")"
  fi

  printf "%s\n" "$tunnel_url" > "$TUNNEL_URL_FILE"
  printf "%s\n" "$tunnel_url"
}

kill_stale "$LEGACY_API_TUNNEL_PIDFILE"

TUNNEL_URL="$(start_api_tunnel)"

echo "[api:dev] Tunnel URL=${TUNNEL_URL}"

cd "$API_APP_DIR"
node scripts/dev-server.mjs "$TUNNEL_URL"

#!/bin/sh
set -eu

# Entrypoint for the Cloudflare Container running upstream iroh-relay 1.7.0.
# The Worker edge owns TLS termination, fail-closed admission gating, and
# per-IP connection rate limiting; this container serves internal HTTP only
# with QAD disabled and checks every Ed25519-authenticated endpoint against
# the Worker's [access.http] allowlist before admitting it.

PORT="${IROH_RELAY_PORT:-8080}"
METRICS_PORT="${IROH_RELAY_METRICS_PORT:-9090}"
RATE_BPS="${IROH_RELAY_RATE_LIMIT_BPS:-67108864}"
RATE_BURST="${IROH_RELAY_RATE_LIMIT_BURST:-16777216}"
AUTH_URL="${IROH_RELAY_AUTH_URL:-}"
CANONICAL_URLS="${IROH_RELAY_CANONICAL_URLS:-}"
MIN_PROTOCOL_VERSION="${IROH_RELAY_MIN_PROTOCOL_VERSION:-}"

if [ -z "$AUTH_URL" ]; then
  echo "IROH_RELAY_AUTH_URL is required (fail-closed access control)" >&2
  exit 1
fi

if [ -z "${IROH_RELAY_HTTP_BEARER_TOKEN:-}" ]; then
  echo "IROH_RELAY_HTTP_BEARER_TOKEN is required (fail-closed access control)" >&2
  exit 1
fi

case "$PORT" in
  ''|*[!0-9]*)
    echo "Invalid IROH_RELAY_PORT: $PORT" >&2
    exit 1
    ;;
esac

case "$METRICS_PORT" in
  ''|*[!0-9]*)
    echo "Invalid IROH_RELAY_METRICS_PORT: $METRICS_PORT" >&2
    exit 1
    ;;
esac

case "$RATE_BPS" in
  ''|*[!0-9]*)
    echo "Invalid IROH_RELAY_RATE_LIMIT_BPS: $RATE_BPS" >&2
    exit 1
    ;;
esac

case "$RATE_BURST" in
  ''|*[!0-9]*)
    echo "Invalid IROH_RELAY_RATE_LIMIT_BURST: $RATE_BURST" >&2
    exit 1
    ;;
esac

escape_toml_string() {
  printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

RELAY_URLS_TOML=""
if [ -n "$CANONICAL_URLS" ]; then
  remaining="${CANONICAL_URLS},"
  while [ -n "$remaining" ]; do
    raw_url="${remaining%%,*}"
    remaining="${remaining#*,}"
    trimmed="$(printf '%s' "$raw_url" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
    if [ -n "$trimmed" ]; then
      escaped="$(escape_toml_string "$trimmed")"
      if [ -n "$RELAY_URLS_TOML" ]; then
        RELAY_URLS_TOML="${RELAY_URLS_TOML}, \"${escaped}\""
      else
        RELAY_URLS_TOML="\"${escaped}\""
      fi
    fi
  done
fi

AUTH_URL_ESCAPED="$(escape_toml_string "$AUTH_URL")"
CONFIG_PATH="/tmp/iroh-relay.toml"

{
  printf 'enable_relay = true\n'
  printf 'http_bind_addr = "0.0.0.0:%s"\n' "$PORT"
  printf 'enable_quic_addr_discovery = false\n'
  printf 'enable_metrics = true\n'
  printf 'metrics_bind_addr = "0.0.0.0:%s"\n' "$METRICS_PORT"
  if [ -n "$RELAY_URLS_TOML" ]; then
    printf 'relay_urls = [%s]\n' "$RELAY_URLS_TOML"
  fi
  if [ -n "$MIN_PROTOCOL_VERSION" ]; then
    printf 'min_protocol_version = "%s"\n' "$(escape_toml_string "$MIN_PROTOCOL_VERSION")"
  fi
  printf '\n[access.http]\n'
  printf 'url = "%s"\n' "$AUTH_URL_ESCAPED"
  printf '\n[limits.client.rx]\n'
  printf 'bytes_per_second = %s\n' "$RATE_BPS"
  printf 'max_burst_bytes = %s\n' "$RATE_BURST"
} > "$CONFIG_PATH"

exec /usr/local/bin/iroh-relay --config-path "$CONFIG_PATH"

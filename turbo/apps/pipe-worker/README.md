# Pipe relay

This Cloudflare Worker pairs one client and one host for a v2 node tunnel.
Both make outbound WebSocket connections to `/v1/pipes/<pipe-id>` with
`mode=tunnel`. The API supplies separate grants to the two roles.
Each HMAC-SHA256 signature covers
`v4:tunnel:<pipeId>:<orgId>:<userId>:<role>:1:<exp>` using
`PIPE_SIGNING_SECRET`, the HKDF-derived signing key. The edge checks
the role, signature and expiry before routing to a Durable Object.
The relay forwards binary messages verbatim. Nodes enforce session tickets
and target permissions. See the [protocol](../../../docs/node-tunnel-protocol.md).

## Observability

Workers Observability Logs are enabled with `redact_query_string: true` so
signed query parameters (`sig`, `exp`) are stripped from native invocation logs.
Each `PipeRendezvous` instance tracks directional bytes and frames in
hibernation-safe WebSocket attachments (rolling counters into DO storage only on
disconnect) and emits one structured JSON `pipe.closed`
event when the pipe terminates:

- Identity: `pipeId`, `orgId`, `userId`
- Lifecycle & timing: `closeOutcome` (`peer_close` | `expired` |
  `pair_timeout` | `peer_gone` | `unpaired_disconnect`), `closeCode`,
  `closeReason`, `paired`, `pairLatencyMs`, `durationMs`
- Connections: `clientConnects`, `hostConnects`
- Traffic: `clientToHostFrames`, `clientToHostBytes`, `hostToClientFrames`,
  `hostToClientBytes`, `totalFrames`, `totalBytes`, `droppedFrames`,
  `droppedBytes`

To forward production logs to Axiom, configure an Axiom dataset (e.g.
`okou-pipe-logs-prod`), an ingest-scoped Axiom API token, and a Cloudflare
Workers Observability Logs destination (e.g. `okou-pipe-prod-logs` targeting
`https://api.axiom.co/v1/logs`), then set the `CF_PIPE_LOGS_DESTINATION`
variable in the `production` GitHub Actions environment. When set,
`.github/scripts/deploy-pipe-worker.sh` attaches that destination to
`observability.logs.destinations` during `wrangler deploy`.

## Session lifetime

After pairing, loss of either connection ends both sides. A fresh session
needs a new grant and a new Yamux handshake. The relay has a 90-second
pairing timeout and a maximum session lifetime of one hour.

## Environments

| Wrangler environment | Worker name            | Route                            |
| -------------------- | ---------------------- | -------------------------------- |
| `test`               | `okou-pipe-test`       | `workers.dev`                    |
| `production`         | `okou-pipe-production` | `pipe.okou.site` (custom domain) |

The API preview job deploys the checked-out relay with the `test` configuration
and a distinct Worker name for each PR (`okou-pipe-preview-pr-<number>`) and
for staging (`okou-pipe-preview-staging`). Each Worker owns its Durable Objects.
The job derives the relay signing key from the same preview secret as the API,
checks `/healthz`, then sets `OKOU_PIPE_RELAY_URL` before API validation.
Closing or merging a PR removes its relay under the API deployment lock.
Pushes to main refresh the staging Worker, which survives PR cleanup.

Production deploys run automatically through `.github/workflows/release-please.yml`
(`deploy-pipe-worker-production`) via `.github/scripts/deploy-pipe-worker.sh`
when a `chore: release main` PR releases `turbo/apps/pipe-worker`, after API and
any Runner promotion in the same release complete. The deploy script derives
`PIPE_SIGNING_SECRET` from `SECRETS_ENCRYPTION_KEY` via HKDF-SHA256
(`okou-pipe-signing-v1`). The workflow then checks
`https://pipe.okou.site/healthz`, which returns `503` if
`PIPE_SIGNING_SECRET` is missing or malformed.

For a manual deploy, supply `SECRETS_ENCRYPTION_KEY`,
`CLOUDFLARE_ACCOUNT_ID`, and `CLOUDFLARE_API_TOKEN` in the environment, then
run `bash .github/scripts/deploy-pipe-worker.sh production` from the repository
root. The Cloudflare token needs Workers Scripts Write and Workers Routes
Write for the account that owns `okou.site`. Deploys restart the Durable
Objects and drop every open socket. Clients need a new session after deployment.

## Preview-only Tunnel v3 `iroh-relay`

In `test` and PR `preview` environments only (`IROH_RELAY_ENABLED=true` and
`IROH_RELAY` Durable Object bound), this Worker also serves a standards-compliant
`iroh-relay 1.7.0` server at the root paths required by `iroh`:

- `GET /relay` — WebSocket upgrade negotiating `iroh-relay-v3` (when
  `IROH_RELAY_CANONICAL_URLS` is configured), `iroh-relay-v2`, and `iroh-relay-v1`
  with BLAKE3 + Ed25519 challenge-response authentication.
- `GET /ping` — Latency probe (`200 OK`, empty body, CORS `*`).
- `GET /generate_204` — Captive-portal / reachability check (`204 No Content`,
  echoing valid `X-Iroh-Challenge` as `X-Iroh-Response: response <challenge>`).
- `POST /v1/iroh/admit` and `POST /v1/iroh/revoke` — HMAC-SHA256 authenticated
  (`PIPE_SIGNING_SECRET`) control endpoints used by Preview API to admit verified
  host/sandbox/bridge `EndpointId`s. The relay fails closed when no endpoint is
  admitted and only forwards datagrams when either the sender or recipient is
  admitted (never an open relay).

Production (`env.production`, `pipe.okou.site`) omits both `IROH_RELAY_ENABLED`
and the `IROH_RELAY` binding, so all v3 relay routes return `404`. Because
Cloudflare Workers do not support UDP, connections routed through this preview
relay do not perform QUIC address discovery (QAD) or UDP hole-punching direct
connections — traffic through this Worker is 100% relayed.

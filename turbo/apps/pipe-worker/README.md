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

## Tunnel v3 `iroh-relay` (Worker + Cloudflare Container)

This Worker also hosts Okou's Tunnel v3 `iroh-relay` across `preview`
(`okou-pipe-preview-pr-<N>`), `test` (`okou-pipe-test`), and `production`
(`pipe.okou.site`, with `IROH_RELAY_ENABLED="false"` by default so all relay
routes return `404` and the Container stays stopped until explicitly enabled):

- **Worker Edge + `IrohRelay` Durable Object**: handles `/ping` (`200 ok`),
  `/generate_204` (`204 No Content`, echoing valid `X-Iroh-Challenge`),
  HMAC-SHA256 authenticated `POST /v1/iroh/admit` and `POST /v1/iroh/revoke`
  control endpoints, per-IP connection rate limiting, and fail-closed gating
  before waking the Container.
- **`IrohRelayContainer` (Cloudflare Container)**: runs the official upstream
  `iroh-relay v1.7.0` binary (`Dockerfile`, SHA-256 pinned, zero fork, QAD
  disabled, `enableInternet = false`) on internal port `8080`. Every incoming
  Ed25519-authenticated client is verified at connection time via upstream
  `[access.http]` calling `http://okou-auth.internal/v1/iroh/authorize`,
  intercepted in-process by `ContainerProxy` (`outboundByHost`) against
  `IrohRelay` DO.
- **Connection-time admission & non-disruptive revocation**: the relay layer
  admits once at connection establishment (both host and client `EndpointId`s
  must be admitted). `POST /v1/iroh/revoke` removes the endpoint from
  `IrohRelay` DO so future relay reconnects are rejected without restarting the
  Container or dropping other users' active relay connections; E2E ticket expiry
  and control-channel revocation handle active session teardown.
- **No UDP hole-punching**: Cloudflare Workers/Containers do not expose UDP
  QAD, so browser and cross-NAT Tunnel v3 sessions are 100% relayed.

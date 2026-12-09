# Pipe relay

This independent Cloudflare Worker is the rendezvous point for `okou pipe`.
A sandbox (`role=client`) and a user's computer (`role=host`) each open an
outbound WebSocket to `/v1/pipes/<pipe-id>`. The `PipeRendezvous` Durable
Object for that ID keeps one current socket per role, sends both a `paired`
text message whenever both are connected, and forwards binary messages
verbatim.

The Worker authenticates WebSocket upgrade requests at the edge before routing
to any Durable Object. An authorized Run calls `POST /api/computer-use/shell/pipes`
with the target host and loopback `port` to obtain a fresh 256-bit `pipeId` and
role-separated HMAC-SHA256 presigned grants (`clientSig` and `hostSig`,
`?role=<client|host>&sub=<orgId>:<userId>&port=<1..65535>&exp=<unixSeconds>&sig=<base64url>`,
valid for at most 1 hour and capped by any remaining host approval TTL). Each
signature covers `v3:<pipeId>:<orgId>:<userId>:<role>:<port>:<exp>` under the
`PIPE_SIGNING_SECRET` Worker secret (64 hex digits, derived via HKDF-SHA256 with
info `okou-pipe-signing-v1` from `SECRETS_ENCRYPTION_KEY`). Missing, malformed,
expired, cross-role, or mismatched grants receive `401 Unauthorized` without
instantiating `PipeRendezvous`. The host-role signed URL is delivered to the
computer over stdin through Desktop Shell, and the host refuses any stream
targeting a port other than the signed `port`. A pipe only carries TCP streams
to the computer's loopback interface; servers behind it (an rsync daemon, a dev
server) are started separately, for example through Desktop Shell.
Multiplexing, flow control and reliability live in the CLI
(`turbo/apps/cli/src/lib/pipe`) and `okou-gateway pipe-host`; the relay never
parses binary frames.

## Observability

Workers Observability Logs are enabled with `redact_query_string: true` so
signed query parameters (`sig`, `exp`) are stripped from native invocation logs.
Each `PipeRendezvous` instance tracks directional bytes and frames in
hibernation-safe WebSocket attachments (rolling counters into DO storage only on
disconnect or socket replacement) and emits one structured JSON `pipe.closed`
event when the pipe terminates:

- Identity: `pipeId`, `orgId`, `userId`
- Lifecycle & timing: `closeOutcome` (`peer_close` | `expired` |
  `pair_timeout` | `peer_gone` | `unpaired_disconnect`), `closeCode`,
  `closeReason`, `paired`, `pairLatencyMs`, `durationMs`
- Connections: `clientConnects`, `hostConnects`, `clientReconnects`,
  `hostReconnects`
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

## Reconnects

Peers sequence their frames and keep them until the other side acknowledges
them, so a dropped connection loses nothing. The relay supports that:

- Every socket close is treated as a drop. The surviving side stays open while
  the other side reconnects to the same pipe; a new socket for a role replaces
  the previous one (which gets `closed` and code 4409).
- Frames that arrive while the peer is away are dropped; the sender replays
  them after the next `paired`, when both sides exchange RESUME.
- A pipe ends only when a peer sends `{"type":"close","reason"}`, or when the
  relay gives up. Either way the relay sends `{"type":"closed","reason"}` to
  every socket before closing it, so peers never rely on close codes that a
  proxy may rewrite.
- `ping` is answered with `pong` through the Durable Object auto-response,
  without waking it, so peers can detect a connection that died silently.

| Limit           | Value | Reason                                       |
| --------------- | ----- | -------------------------------------------- |
| Pair timeout    | 90 s  | Desktop Shell wake plus Node startup on host |
| Reconnect grace | 90 s  | Peers retry for 60 s after a drop            |
| Pipe lifetime   | 1 h   | Bounded by host approval TTL (max 1 hour)    |

## Environments

| Wrangler environment | Worker name            | Route                            |
| -------------------- | ---------------------- | -------------------------------- |
| `test`               | `okou-pipe-test`       | `workers.dev`                    |
| `production`         | `okou-pipe-production` | `pipe.okou.site` (custom domain) |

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
Objects and drop every open socket. Pipes with valid grants reconnect and
resume.

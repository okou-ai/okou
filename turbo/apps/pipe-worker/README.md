# Pipe relay

This independent Cloudflare Worker is the rendezvous point for `okou pipe`.
A sandbox (`role=client`) and a user's computer (`role=host`) each open an
outbound WebSocket to `/v1/pipes/<pipe-id>`. The `PipeRendezvous` Durable
Object for that ID keeps one current socket per role, sends both a `paired`
text message whenever both are connected, and forwards binary messages
verbatim.

The relay does not authenticate either side. The pipe ID is 32 random bytes
created by the sandbox and delivered to the computer only through Desktop
Shell, which already checks that the Run may use that computer. A pipe only
carries TCP streams to the computer's loopback interface; servers behind it
(an rsync daemon, a dev server) are started separately, for example through
Desktop Shell. Multiplexing, flow control and reliability live in the CLI
(`turbo/apps/cli/src/lib/pipe`); the relay never parses binary frames.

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
| Pipe lifetime   | 3 h   | A Run lasts at most two hours                |

## Environments

| Wrangler environment | Worker name            | Route                            |
| -------------------- | ---------------------- | -------------------------------- |
| `test`               | `okou-pipe-test`       | `workers.dev`                    |
| `production`         | `okou-pipe-production` | `pipe.okou.site` (custom domain) |

Production deploys run automatically through `.github/workflows/release-please.yml`
(`deploy-pipe-worker-production`) when a `chore: release main` PR releases
`turbo/apps/pipe-worker`, using `CF_ACCOUNT_ID` and
`CF_API_WORKER_DEPLOY_API_TOKEN` (which needs `Workers Scripts Write` and
`Workers Routes Write` on `okou.site`). For a manual deploy, run
`pnpm run deploy:production` from this directory with a Cloudflare account that
owns the `okou.site` zone. Deploys restart the Durable Objects and drop every
open socket; open pipes reconnect and resume.

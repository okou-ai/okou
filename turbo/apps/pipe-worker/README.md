# Pipe relay

This independent Cloudflare Worker is the rendezvous point for `okou pipe`.
A sandbox (`role=client`) and a user's computer (`role=host`) each open an
outbound WebSocket to `/v1/pipes/<pipe-id>`. The `PipeRendezvous` Durable
Object for that ID pairs exactly one socket per role, sends both a `paired`
text message, and then forwards binary messages verbatim until either side
closes.

The relay does not authenticate either side. The pipe ID is 32 random bytes
created by the sandbox and delivered to the computer only through Desktop
Shell, which already checks that the Run may use that computer. The host side
of the CLI enforces what a stream may reach (`rsync --server` and loopback TCP
ports). Multiplexing and per-stream flow control live in the CLI
(`turbo/apps/cli/src/lib/pipe`); the relay never parses frames.

| Limit            | Value | Reason                                       |
| ---------------- | ----- | -------------------------------------------- |
| Pair timeout     | 90 s  | Desktop Shell wake plus Node startup on host |
| Pipe lifetime    | 3 h   | A Run lasts at most two hours                |
| Sockets per role | 1     | Further sockets get `409`                    |

## Environments

| Wrangler environment | Worker name            | Route                            |
| -------------------- | ---------------------- | -------------------------------- |
| `test`               | `okou-pipe-test`       | `workers.dev`                    |
| `production`         | `okou-pipe-production` | `pipe.okou.site` (custom domain) |

Deploy manually with `pnpm exec wrangler deploy --env production` from this
directory, using a Cloudflare account that owns the `okou.site` zone.

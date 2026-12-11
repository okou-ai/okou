# Node Tunnel Protocol (v1)

This is the wire contract between Okou **nodes** (processes running the
`okou-gateway` Rust core: the Desktop-embedded node and the Linux Gateway) and
**clients** (the browser App, the CLI in a sandbox, and a CLI on the same
machine). Rust and TypeScript both implement it. Every encoding rule below is
pinned by the shared fixtures in `fixtures/node-tunnel/`; both test suites must
load those files instead of re-deriving byte layouts.

## Layers

| Layer | Responsibility                                                                  |
| ----- | ------------------------------------------------------------------------------- |
| L1    | Link: loopback WebSocket or the `pipe-worker` relay WebSocket                   |
| L2    | Reliability (seq/ACK/RESUME, replay); enabled only on non-loopback links        |
| L3    | Session: handshake, ticket, re-authentication, stream multiplexing, GOAWAY      |
| L4    | Targets: `OPEN{target}`, END = TCP FIN, RST = TCP RST with an error code        |
| L5    | Services: HTTP/1.1 + JSON on a tunnel stream (`svc:meta`, `svc:fs`, `svc:exec`) |

## L1 Links

### Loopback

- The node listens on `127.0.0.1` only. It prefers port `43127`; when that port
  is taken it binds an ephemeral port and reports the bound port to the API in
  host registration (`localPort`).
- `GET /v1/tunnel` with `Upgrade: websocket` opens a tunnel. When an `Origin`
  header is present it must match the browser origin allowlist (`https`
  `okou.ai`, `*.okou.ai`, `*.vm0.ai`, `*.vm0.dev`; `http` `localhost` or
  `127.0.0.1`). Requests without `Origin` come from local non-browser
  processes and still need a valid ticket in the handshake.
- Each binary WebSocket message carries exactly one frame. Text messages are
  ignored.
- The same port serves the services directly over HTTP (`/v1/meta`,
  `/v1/fs/*`, `/v1/exec`) for local callers, with the same ticket rules.
- The client must verify that `welcome.nodeId` equals the host ID it expected
  from the API before using a loopback session; a mismatch means another
  process owns the port, and the client must close the socket.

### Relay

- The client asks the API for a tunnel pipe for one Remote Device connection.
  The API creates a relay pairing grant (the existing HMAC grant between API and
  `pipe-worker`) and publishes Ably `pipeWake` with `mode: "tunnel"` on the
  node's host channel. Only nodes that advertise the `node.tunnel.v1`
  capability receive `mode: "tunnel"`.
- The node dials `wss://pipe.okou.site/v1/pipes/{pipeId}?role=host&...`; the
  client dials the same pipe with `role=client`. The relay pairs them and
  forwards binary messages unchanged.
- Relay control stays as it is today: text `ping`/`pong`, and JSON text
  `{"type":"paired"}`, `{"type":"closed","reason":...}`,
  `{"type":"close","reason":...}`. WebSocket close codes `4400`–`4499` are
  terminal; any other close or error triggers a reconnect.

## Frames

Every frame has a 9-byte header followed by the payload:

```text
type (u8) | streamId (u32, big-endian) | seq (u32, big-endian) | payload
```

The payload of one frame is at most `65536` bytes.

| Type | Name    | Stream | Payload                                                                                         |
| ---- | ------- | ------ | ----------------------------------------------------------------------------------------------- |
| 0x01 | OPEN    | n > 0  | UTF-8 JSON `{"target": string, "reason"?: string, "threadId"?: string, "threadTitle"?: string}` |
| 0x02 | OPEN_OK | n > 0  | empty                                                                                           |
| 0x03 | DATA    | n > 0  | raw bytes                                                                                       |
| 0x04 | WINDOW  | n ≥ 0  | u32 BE credit increment (stream `0` = connection window)                                        |
| 0x05 | END     | n > 0  | empty; sender will send no more DATA (half-close, TCP FIN)                                      |
| 0x06 | RST     | n > 0  | UTF-8 JSON `{"code": string, "message": string}`                                                |
| 0x07 | ACK     | 0      | u32 BE count of sequenced frames received                                                       |
| 0x08 | RESUME  | 0      | u32 BE count of sequenced frames received                                                       |
| 0x09 | GOAWAY  | 0      | UTF-8 JSON `{"lastStreamId": number, "reason": string}`                                         |
| 0x0A | CONTROL | 0      | UTF-8 JSON session control message (see L3)                                                     |

Receivers reject a frame shorter than 9 bytes, an unknown type, or a payload
above the limit by closing the link with reason `protocol_error`.

The legacy pipe modes (`forward`, `remote`, `directories`) keep their own OPEN
payload (`{"v":1,"port":...}`) and plain-text RST payload. Frame types
`0x09`–`0x0A` and the JSON OPEN/RST payloads exist only in `tunnel` mode.

## L2 Reliability (relay links only)

- Every frame except ACK and RESUME is **sequenced**. The first sequenced frame
  a side sends after the tunnel starts has `seq = 0`; each following sequenced
  frame increments it by one, wrapping at `2^32`.
- ACK and RESUME carry `seq = 0` and are never sequenced or replayed.
- A receiver accepts only the frame whose `seq` equals its received count and
  drops duplicates. The ACK/RESUME payload is that cumulative count: after
  accepting seq `0`, the count is `1`.
- A side sends ACK after every 256 KiB of accepted frames and on every 10 s
  heartbeat.
- The sender keeps unacknowledged frames in a replay buffer bounded to 4 MiB;
  while the buffer is full it stops sending new DATA (the connection window).
- On every relay `paired` message, each side sends RESUME with its received
  count, then retransmits every replay entry whose `seq` is at least the
  peer's count. A RESUME count lower than an already received ACK means the
  peer lost acknowledged data; the session fails.
- Heartbeat every 10 s; 30 s of relay silence means the relay link is dead.
  Reconnect with delays 100, 250, 500, 1000, 2000 ms (then 2000 ms) until 60 s
  after the link went down; after that the session fails.
- Session state (streams, windows, replay) is owned by the session, not the
  link, so a later link type can resume an existing `sessionId`.

On loopback links every frame has `seq = 0`, receivers ignore `seq`, and ACK
and RESUME are never sent.

## L3 Session

### Handshake

The first frame on a new link is CONTROL `hello` from the client. The node
answers with CONTROL `welcome` or CONTROL `error` followed by closing the link.
No other frame is valid before `welcome`.

```json
{
  "type": "hello",
  "versions": [1, 1],
  "ticket": "<node ticket>",
  "client": { "kind": "web", "version": "8.943.1" }
}
```

`versions` is the inclusive `[min, max]` protocol range the client speaks;
`client.kind` is `web` or `cli`.

```json
{
  "type": "welcome",
  "version": 1,
  "nodeId": "<host id>",
  "kind": "desktop",
  "nodeVersion": "1.8.0",
  "services": ["svc:meta", "svc:fs", "svc:exec", "tcp"],
  "limits": {
    "maxStreams": 128,
    "maxFramePayload": 65536,
    "streamWindow": 4194304,
    "connectionWindow": 4194304
  },
  "sessionId": "<uuid>",
  "ticketExp": 1767225600
}
```

`kind` is `desktop` or `gateway`. `services` lists the targets this session's
ticket allows and the node offers.

```json
{ "type": "error", "code": "ticket_expired", "message": "Ticket expired" }
```

Handshake error codes: `unsupported_version`, `ticket_invalid`,
`ticket_expired`, `wrong_audience`, `protocol_error`.

### Re-authentication

Before `ticketExp`, the client may send CONTROL
`{"type":"reauth","ticket":"<new ticket>"}`. The new ticket must have the same
`aud` and `sub`. The node answers `{"type":"reauthOk","ticketExp":n}` or an
`error` (the session stays usable until the old ticket expires). After
`ticketExp` the node rejects new OPENs with RST `unauthorized`; open streams
continue.

### Revocation

When the node receives Ably `accessRevoked`, it closes every tunnel session
(and every legacy pipe host) with reason `access_revoked`.

### Multiplexing

- Clients open odd stream IDs, nodes open even stream IDs. A stream ID is never
  reused within a session.
- At most 128 streams are open at once; extra OPENs get RST
  `too_many_streams`.
- Each stream starts with 4 MiB of send credit in each direction and the
  connection starts with 4 MiB. DATA consumes both. The receiver returns stream
  credit with WINDOW frames (stream ID `n`) and connection credit with WINDOW
  (stream ID `0`) after it has delivered at least 256 KiB to the consumer.
  DATA beyond the granted credit resets the stream with `flow_control`.
- Senders schedule streams round-robin, at most one frame per stream per turn.

### GOAWAY

Before an upgrade or restart, the node sends GOAWAY with the highest client
stream ID it accepted. It rejects later OPENs with RST `going_away`, lets open
streams finish, and closes the link once they end (or after 30 s). The client
must open new streams on a new session.

When the node shuts down (Desktop quits or the Gateway stops), it sends GOAWAY
`shutdown` and closes the sessions that remain with reason `shutdown`.

## Tickets

Tickets are compact JWS strings signed with Ed25519 by the API:

```text
base64url(header) "." base64url(payload) "." base64url(signature)
```

- Header: `{"alg":"EdDSA","typ":"okou-node-ticket","kid":"<key id>"}`.
- Payload:

| Field   | Meaning                                                           |
| ------- | ----------------------------------------------------------------- |
| `iss`   | Always `okou-api`                                                 |
| `aud`   | Node ID (the computer-use host ID)                                |
| `sub`   | `<orgId>:<userId>` of the accessor                                |
| `scope` | Array of granted targets: `svc:meta`, `svc:fs`, `svc:exec`, `tcp` |
| `iat`   | Issued-at, Unix seconds                                           |
| `exp`   | Expiry, Unix seconds; the API issues 5-minute tickets             |
| `jti`   | Unique ticket ID                                                  |
| `link`  | Optional. `loopback` limits the ticket to the loopback link       |

- The signing key is derived by the API with HKDF-SHA256 from
  `SECRETS_ENCRYPTION_KEY` and the info string `okou-node-ticket-ed25519-<kid>`.
  Rotating the key means adding a new `kid`; the API publishes every active
  public key.
- Nodes fetch `GET /api/node-tunnel/keys` from their API origin
  (`{"keys":[{"kid":"v1","publicKey":"<base64url raw 32 bytes>"}]}`), cache it,
  and refetch at most once per minute when a ticket names an unknown `kid`.
- A node accepts a ticket only when the signature verifies, `typ` and `alg`
  match, `iss` is `okou-api`, `aud` equals its node ID, `exp` is later than the
  current time, and `link` is absent or `loopback`. The node does not check
  `iat`.
- A `link: "loopback"` ticket opens a session only on the loopback link. The
  node rejects it with `ticket_invalid` in a relay `hello` and in a `reauth` on
  a relay session.
- Browser sessions may request only `svc:meta` and `svc:fs`. With Remote Device
  access approval the API issues a normal ticket. Without approval it issues a
  `link: "loopback"` ticket for the user's own online host that reports a
  loopback port, since only a browser on the same machine can reach that link;
  relay pipes still require approval.
- Agent tokens (the CLI) need the `computer-use:shell:write` capability and a
  device authorized for the run, and may request every scope.

## L4 Targets

| Target                   | Scope      | Who                      |
| ------------------------ | ---------- | ------------------------ |
| `svc:meta`               | `svc:meta` | web, cli                 |
| `svc:fs`                 | `svc:fs`   | web, cli                 |
| `svc:exec`               | `svc:exec` | cli                      |
| `tcp://127.0.0.1:<port>` | `tcp`      | cli (`okou remote pipe`) |

The node answers OPEN with OPEN_OK or RST. Stream error codes:

| Code               | Meaning                                               |
| ------------------ | ----------------------------------------------------- |
| `refused`          | Target connection refused or unknown target           |
| `timeout`          | Target did not accept within 10 s                     |
| `policy_denied`    | Ticket scope or client kind does not allow the target |
| `unauthorized`     | Ticket expired; re-authenticate                       |
| `too_many_streams` | More than 128 open streams                            |
| `flow_control`     | Peer sent DATA beyond the granted window              |
| `going_away`       | Session is draining after GOAWAY                      |
| `internal`         | Unexpected node failure                               |

`svc:*` streams carry exactly one HTTP/1.1 request and its response; the node
closes the stream (END) after the response. `tcp://` streams carry raw bytes.

## L5 Services

Every request needs `Authorization: Bearer <ticket>` whose scope covers the
service, also on tunnel streams. `X-Okou-Reason`, `X-Okou-Thread-Id` and
`X-Okou-Thread-Title` label the Desktop Logs record (see Activity Log);
`traceparent` is propagated to logs. Errors use
`{"error":{"code":string,"message":string}}` with codes `bad_request`,
`unauthorized`, `policy_denied`, `not_found`, `permission_denied`, `conflict`,
`internal`.

### `svc:meta`

- `GET /v1/meta` → `200`
  `{"nodeId","kind","os","arch","versions":{"node":string,"desktop":string|null},"services":[...],"permissions":{"accessibility":bool,"screenRecording":bool}|null,"workspaces":[{"id":string,"path":string}]}`
- `PUT /v1/meta/workspaces` with `{"workspaces":[{"id","path"}]}` → `204`.

### `svc:fs`

- `GET /v1/fs/list?path=` → the directory listing shape of the legacy
  `/directories` endpoint.
- `GET /v1/fs/search?workspace=&q=&limit=` → the result shape of the legacy
  `/files/search` endpoint. `workspace` is the absolute workspace root path (a
  chat thread workspace is `{connectionId, path}`), so search works on nodes
  without a workspace mapping. Ignore rules and ranking match the Desktop `@`
  search.
- `GET /v1/fs/read?path=` → streamed file body; supports a single
  `Range: bytes=a-b` (`206`).
- `PUT /v1/fs/write?path=` → streams the body to a temporary file in the target
  directory and atomically renames it; `204`.

Directory archives are intentionally not part of `svc:fs`; directory transfer
uses rsync over `svc:exec`.

### `svc:exec`

`POST /v1/exec` with `Upgrade: okou-exec/1`, `Connection: Upgrade`,
`Content-Type: application/json`, a `Content-Length` body
`{"argv":[...]}` or `{"script":"..."}` plus optional `cwd` (default: the home
directory), `env` (object), `timeoutMs`, and for a script `maxTransferBytes`.
The node answers `101 Switching Protocols` and then both sides exchange exec
messages on the same byte stream:

```text
type (u8) | length (u32, big-endian) | payload (length ≤ 65536)
```

| Type | Direction     | Payload                                                                                   |
| ---- | ------------- | ----------------------------------------------------------------------------------------- |
| 0x01 | client → node | STDIN bytes                                                                               |
| 0x02 | client → node | STDIN_EOF (empty)                                                                         |
| 0x03 | client → node | SIGNAL, UTF-8 name: `INT`, `TERM`, `KILL`; sent to the whole process group                |
| 0x11 | node → client | STDOUT bytes                                                                              |
| 0x12 | node → client | STDERR bytes                                                                              |
| 0x13 | node → client | EXIT, JSON `{"code":number\|null,"signal":string\|null,"timedOut":bool}`                  |
| 0x14 | node → client | ERROR, JSON `{"code":string,"message":string}` (spawn failure)                            |
| 0x15 | node → client | STARTED (script), JSON `{"pid":number,"stdoutPath":string,"stderrPath":string}`           |
| 0x16 | node → client | TRUNCATED (script), JSON `{"stream":"stdout"\|"stderr","bytesSent":number,"path":string}` |

EXIT (or ERROR) is the last message; the node then ends the stream. There is
no PTY.

A `script` runs like one command typed into a new terminal window, which is
what `okou remote exec` expects:

- It runs as `$SHELL -c <script>` (default `/bin/zsh` on macOS, `/bin/sh`
  elsewhere) with the environment the login shell sets up. The node reads that
  environment once per process by running `$SHELL -l -i -c` without a
  terminal; if that fails, scripts use the node's own environment. `env`
  entries override it.
- It runs in its own session, with stdout and stderr written to private files
  under `$TMPDIR/okou-remote-host-<uid>/<id>/`. STARTED reports the process
  and these files. The node relays each file up to `maxTransferBytes`; past
  that it sends TRUNCATED once and the rest stays in the file. EXIT adds
  `stdoutBytes` and `stderrBytes`, the totals the script wrote.
- Closing or resetting the stream only stops the relay. The command keeps
  running, as with the legacy remote exec, and the node still records its
  exit. Send SIGNAL to stop it.
- Files are removed after the exit unless output was cut by
  `maxTransferBytes` or exceeds the activity log preview; those stay for an
  hour.

An `argv` command (rsync) is attached to its stream:

- Its stdout and stderr are pipes the node reads only while the stream has
  send credit, and it stops reading the stream while the child stdin pipe is
  full, so backpressure reaches the child pipes.
- Closing or resetting the stream before EXIT cancels it: the node sends
  SIGTERM to the process group, then SIGKILL after 2 s.
- rsync runs as `rsync --server ...`; the CLI points `rsync -e` at a bridge
  that opens `svc:exec`.

### Activity Log

The node appends records to `~/.okou/pipe/activity.jsonl`, which Desktop Logs
reads, in the same format as the legacy pipe host. Labels come from the request
headers above (services) or the OPEN payload (`tcp`); the CLI sends the reason
and the run's chat thread, which the API returns with the ticket.

- `exec`: `running` with `pid`, `cwd`, the labels, and for a script the output
  files (Desktop shows live output from them), then `succeeded`/`failed` with
  the exit status and the first 64 KiB of stdout and stderr.
  `stdoutTruncated`/`stderrTruncated` mark longer output, whose files a script
  record keeps. An `argv` command whose client ends the stream first is
  `cancelled`.
- rsync `upload`/`download`: `running`, then `succeeded`/`failed`/`cancelled`
  with `bytesTransferred` instead of output.
- `upload` through `PUT /v1/fs/write`: one `succeeded` record.
- `pipe`: one record per forwarded port and session, `running` at the first
  `tcp` stream to the port and `succeeded` when the session ends.

## Legacy Endpoints

For clients that still use the legacy transports (builds from before the
tunnel, and current builds while the `nodeTunnel` switch is off), the node also
serves on the same port, with `Authorization: Bearer <localToken>` and the same
Origin allowlist and CORS rules as the retired Swift loopback server:

- `GET /ping` → `{"hostId":string|null,"appVersion":string}`
- `GET /directories?path=`
- `GET /files/search?workspaceId=&q=&limit=`

The legacy pipe modes (`forward`, `remote`, `directories`) are unchanged.

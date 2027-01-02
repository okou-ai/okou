# Node Tunnel Protocol

## Tunnel v3

The only transport is iroh over QUIC. Registration uses `node.tunnel.v3`
and `node.v3.presence.v1`. Grouped sessions additionally require
`node.service.v1` and `node.resources.v1`. A V3 host joins the authenticated
Ably channel returned by registration. The API verifies endpoint ownership,
issues endpoint-bound tickets and authorizes individual interactive streams.
The browser and CLI dial with
ALPN `okou/tunnel/3`, directly or via an authenticated iroh
relay. Each operation uses a QUIC bidirectional stream. The control handshake
requires version 3 and the expected endpoint ID. A missing capability, failed
dial, rejected grant or expired authorization fails that operation. There is
no protocol downgrade. Upgrade the API, host, Web, CLI and Guest together.

Node advertises at most 16 unique direct socket addresses. When the list
overflows on Linux, Node uses local interface and route information to prefer
possible public mappings and default-route addresses. It omits addresses
owned only by non-default veth links. If interface information is unavailable,
Node takes the first 16 addresses in string order. Selection affects only the
advertised hints. The endpoint keeps its existing sockets and relay settings.

Standalone Node trims the resolved host name and limits it to 253 UTF-16
code units at a character boundary, matching the API's display-name handling.
This leaves the configured name and installation ID intact.

Flow control, FIN, STOP_SENDING and RESET_STREAM belong to QUIC. A full stdin
queue suspends reads until there is space. The local process and Guest socket
adapters use local socket protocol 4. The adapter starts each data socket with
a unique 32-bit big-endian stream ID. A zero-length record signals FIN.
To cancel even under backpressure, the CLI writes the ID to the existing
control socket or child stdin. IDs and records stay on the local machine.

A Thread-addressed Sandbox uses one iroh endpoint per Run. Tickets bind
the Thread, Run, endpoint and permitted service.

### Browser loopback adapter

On a new V3 Control session, the browser on `https://app.okou.ai` can open
`ws://127.0.0.1:18443/v3/window` using WebSocket. If the socket cannot open,
use browser iroh for this page. Once open,
authentication or dial failures end the attempt. Renewal keeps the same link.

Control replies are JSON text. If the socket closes before a reply, the
handshake deadline expires or a binary frame arrives in place of a reply,
discard that socket and stop automatic dialing for the failed exchange.
Fresh demand starts a new handshake with a new challenge and ticket.

When a Control dial fails, the adapter can close the WebSocket with private
code `4000` and one fixed reason. The browser recognizes the following reasons
only for the dial exchange. It exposes the reason as the code on
`LocalBridgeResponseError` and includes it in the error message.

- `invalid_dial` indicates that the adapter could not read a valid dial request.
  `authorization_timeout` includes time spent waiting for the browser's ticket.
- `ticket_invalid`, `ticket_expired` and `wrong_audience` come from ticket
  verification. An unavailable verification key also yields `ticket_invalid`.
- `bridge_grant_missing`, `nonce_mismatch`, `wrong_service` and `host_changed`
  identify a failed grant or local identity check.
- `invalid_target`, `invalid_routes` and `endpoint_setup_failed` identify
  failures preparing the iroh connection.
- `connect_start`, `handshake_failed` and `connection_failed` distinguish a
  failure to start the connection, a failed QUIC handshake and other iroh
  connection errors. `dial_timeout` covers both an iroh timeout and expiry
  of the adapter's dial deadline. The adapter can also observe `access_revoked`
  or `shutdown` while connecting.

Never forward raw errors, credentials, addresses or unknown close text.
Older browsers ignore the close details. A peer without a recognized reason
or an abrupt disconnection still produces the generic close error. The
browser's own handshake deadline and caller cancellation remain local.

The resident node checks Host and Origin. It signs the newline-separated
values `okou-loopback-v3`, local device ID, browser challenge and fresh
node nonce with its registered iroh key. The existing connect request verifies
the proof against the user's non-revoked host in the current organization.
The browser waits for that nonce in the API response before sending credentials.
The node verifies the ticket and nonce and dials only the signed endpoint and
routes. The browser trusts the local machine and its verified adapter.
The loopback WebSocket carries service traffic in the clear, including
interactive traffic for peers supporting stream grants. Authenticated
iroh QUIC protects all traffic between machines, including relay paths.
With browser WASM the QUIC connection starts in the browser itself.

The initial socket owns the QUIC connection, carries cancellation IDs and
answers `stats` requests with the selected path, RTT and relay hostnames.
Each additional socket presents the session handle and verifies a separate
listener key before carrying one bidirectional stream. Binary messages contain
up to 64 KiB of stream bytes. Only an empty binary message signals FIN for
one direction. A WebSocket close before FIN interrupts the transfer, even
when the WebSocket closes cleanly. If the V3 control stream ends first, the
session ends and any download still waiting for its own FIN is interrupted.
A local reset cancels both halves even when the data socket is blocked.

After the dial, the bridge can send a best-effort WebSocket close with
private code `4001`. Both socket types can report `connection_closed` for
a lost QUIC connection. The bridge control socket can report `session_ended`
when the resident session is cancelled. A stream socket can report
`stream_reset` when the peer resets the QUIC receive direction or
`forward_failed` for another forwarding failure. The bridge never waits
for a blocked socket to deliver a diagnostic.

These labels identify interruptions only. The reader accepts only the
listed reasons for that socket and code. When the V3 control stream fails
before FIN, other affected downloads distinguish its failure from their
own. A lost QUIC connection affects the whole session. Without a recognized
reason, the reader can describe the observed socket closure or session
abort. A queued FIN still completes the download. Close details never
authorize a retry or replace FIN.

Each download starts with 16 frame credits. The adapter pauses
QUIC reads at zero. After consuming eight nonempty frames the browser sends
the JSON string `"ack:<stream UUID>"` on the control socket to replenish eight
credits. The browser also limits each data socket's queued uploads to 1 MiB
using `bufferedAmount`. These messages stay on the local machine.

### Presence and access

The host routes under `/api/node-tunnel/v3` serve both devices and Runs.
A device sends its installation and runtime state to `register`. Its
`deviceId` stays the same across restarts. For deployed clients, the
registration response and subsequent `state`, `realtime-token` and
`unregister` requests carry that UUID as `hostId`. The device ticket's
`aud` and the device's `welcome.nodeId` carry the same UUID.

The API verifies the signed transport and echoes its `endpointId`. The host
sends this ID with its device credential or signed-in session on subsequent
requests. A change of addresses can use `state`. A new endpoint must register
again before joining presence. A late update or unregister from the previous
endpoint cannot change the new registration. Native clients still send
`irohTransport.endpointRegistration: true` on registration for the preceding
API during deployment. The current API always requires an endpoint.

Thread endpoints require the Run assignment and endpoint proof described
below. A device cannot use a Run credential, and a Run cannot use a device
credential.

Registration returns a `v3Channel`. The host authenticates with the API to
attach and publish presence. A standalone node uses
`computer-use-node:<deviceId>:<endpointId>` and its device ID as
the Ably client ID. The server checks the owning account and organization
before issuing credentials. For standalone nodes, both required identity fields
in the v1 relay token contain `connection:<deviceId>`. Relay selection and
scope checks still use the actual organization.

Only a user session can list assigned workspace paths or sync personal and
workspace skills. The standalone credential can read access versions for its
own registration. Shared members are identified by a connection-specific UUID.

Ably owns online status and reconnects. Notifications carry no grants,
credentials or operation payloads. Each new device session requires an attached
host and a fresh registration check with the API.

The API excludes hosts below their product's minimum version from new
connections. Registration and state sync return HTTP 426. A host that
advertises `node.update.v1` can also receive `updateRequested` when renewing
its presence token. Only the current registration receives that notification.
The host selects and verifies the release through its own updater.

In standalone `--service` mode, abnormal failures recover in-process rather than
exiting on every failure into a service-manager restart loop. Process-scoped
state (`RunningNode`, the `<config>.doctor` Unix socket, and macOS screen
permission monitoring) stays alive across retries while each registration
attempt creates a fresh `NodeContext` and ephemeral `IrohHost` (awaiting
`127.0.0.1:18443` loopback teardown between attempts). Unexpected presence
listener termination, `realtime-token` HTTP 401/409 rejections, and a
five-minute continuous offline watchdog end the attempt cleanly without waiting
on local detached terminals. Normal retries use memory-held jittered
exponential backoff (5 seconds up to 5 minutes). A `v3-access` HTTP 409 gets
one immediate registration retry so outdated hosts can discover HTTP 426.
A 409 from `unregister` for the same endpoint preserves that retry. A 401
from `unregister` cancels it, but preserves any explicit upgrade requirement.
HTTP 401 and repeated or other HTTP 409 rejections back off for 15–30 minutes.
Both retry backoff and the unhealthy timer reset only after 60 seconds of
continuous online attachment. Managed `--service` installations check the
release manifest immediately on HTTP 426, or after five minutes of continuous
unhealthiness (rate-limited to a 15–30 minute cooldown with per-version failure
deduplication), and exit cleanly once only after promoting a verified candidate
strictly newer than the running version. Healthy online hosts never self-update
on ordinary releases, foreground `okou-node run` retains single-attempt
fast-fail behavior, and `SIGTERM`/`SIGINT` cancels backoff sleeps and in-flight
update downloads immediately.

Before registration, presence token renewal and recovery updates, the service
checks that its startup credential still matches the configured credential.
If that check fails, the service backs off without adopting another account.
It checks again before replacing the executable after a download.

While sessions are active, the host reads access versions on `accessChanged`,
on reattach and every 30 seconds to catch missed notifications. A temporary
Ably disconnect blocks admission while existing sessions continue under
API checks. A failed read cannot extend the last successful check past
60 seconds. A changed grant ends affected sessions immediately when read.
Loss of host authority or termination of the subscription ends all sessions
for that registration.

The API signs `access_version` into V3 host tickets before handing them to the
caller. The signed `eid` binds the ticket to one endpoint. The access version
contains Control and Network counters and, for a sharing recipient, an
opaque member ID. The node compares the relevant counters on admission and
throughout the session. A counter advances
in the same statement as the corresponding revocation, so a rapid regrant
cannot restore an old ticket. Removing a recipient retires the member ID,
including for interactive sessions. Interactive access is independent of
agent service grants. Sandbox Agent and Context streams require a live local publication.

Interactive streams require `streamGrants: true`. The host advertises this
only for a `web` viewer with a versioned owner Control ticket allowing
Terminal or Desktop. Native viewers also identify as `web`. CLI, agent and
Sandbox sessions cannot use interactive streams. The browser sends
`deviceId`, `sessionId` and `operation` (`terminal` or `desktop`) to
`POST /api/node-tunnel/v3/authorize-stream`. The API checks the signed-in
user's access and organization reverification policy and audits the result.
The private, no-store response contains an `id` and a signed `ticket`.
The ticket type is `okou-node-stream`. Its `jti` is the returned ID.
The host verifies the signature, issuer, host, endpoint, subject, sharing
membership, session ID, operation and expiry. It consumes the ID once on
that QUIC session. The 45-second window applies to opening
the stream. It does not limit an established session. A stream grant cannot
open or renew a tunnel. A browser connection ticket alone cannot open a shell or screen.

## Computer service sessions

Use `POST /api/node-tunnel/v3/connect` to obtain the signed ticket, endpoint
ID and routes. The caller must request `service=control` or
`service=network`. The API checks grants and signs one service in `scope`
with an explicit `operations` allowlist. The welcome advertises that service.
Thread dials use `service=sandbox`. A Sandbox network ticket carries the same
`svc:network` scope and `tcp` operation as a device, plus the Run binding.
A Sandbox Control ticket carries `svc:control` and exactly one of `fs` or
`exec`. Agent and Context tickets name the authorized target directly.

For a new dial, native agents and verified loopback adapters can use registered
direct addresses if the relay directory is unavailable. Browser WASM needs a
current relay grant. Device clients that renew use the same connection with the
original service and `renewEndpoint=<endpoint ID>`. The API verifies current
access and the endpoint again and returns a ticket without fetching new
routes or relay credentials. Thread clients repeat the original Sandbox dial
request and check the Thread, Run and endpoint before sending
`reauth` on the existing connection.

| Service       | Operations                                                                                         | Example stream header                                                   |
| ------------- | -------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------- |
| `svc:control` | `exec`, `fs`, `terminal`, `desktop`, `resources`, `meta`, `chrome-profiles`, `chrome`, `agent-pty` | `{"target":"svc:control","operation":"fs"}`                             |
| `svc:network` | `tcp`                                                                                              | `{"target":"svc:network","operation":"tcp","address":"127.0.0.1:8080"}` |

An external Agent starts with a local verifier and sends its SHA-256
challenge to `remote_connect`. MCP returns an opaque permit bound to the
challenge, OAuth principal, organization, client, device, endpoint, service
and access version. Its deadline is the earliest of OAuth expiry, service
grant expiry and one hour after issue. The permit cannot authenticate
ordinary API calls. See the [dialer guide](../crates/okou-node/README.md#connect-from-an-mcp-client).

The dialer presents `permit`, `verifier` and `operation` to
`POST /api/mcp/remote/ticket`. A renewal also supplies `renewEndpoint`.
Each exchange checks membership, feature availability, the current device
grant and the pinned access version. Each ticket carries a single operation,
a fixed access deadline and an expiry of at most five minutes (90 seconds
for Chrome). The dialer sends `reauth` on the active connection. It stops
on renewal failure and never replays a stream.

Hosts advertising `node.agent-pty.v1` and `node.terminal.v1` accept
`agent-pty` requests for non-owner CLI Control tickets, using a separate pool
of up to 16 Agent PTYs. It does not grant the human `terminal` or `desktop`
operation. An input with `ack: true` requests an `inputQueued` frame with an
`accepted` boolean confirming queue admission only. Native `herdr-core` CLI
commands run directly over `svc:exec`.

Both sides use the existing framing and operation payloads. The Node checks
the signed operation before dispatch. The browser and an agent have different
identities and tickets. Browser Control excludes raw exec and TCP. For
Terminal or Desktop, include the stream grant in the opening header, e.g.
`{"target":"svc:control","operation":"desktop","authorization":{"ticket":"..."}}`.
The host verifies it locally without a pairing record or key exchange.
Desktop video and input share one QUIC stream. Clipboard identifies its
active desktop on that same Control session.

Concurrent browser consumers of the same device, identity and service share
a dial and ticket renewal. Closing a stream leaves siblings running. The browser
drops the session when the last consumer releases it. CLI processes share local
daemons within an authorization context and device. Several TCP listeners can
share Network.

The CLI keeps interactive Control traffic, rsync (`svc:exec`) and native file
transfers (`svc:fs`) on separate Control connections. Each transfer daemon
reuses its original ticket without renewal so a control timeout behind bulk
data cannot interrupt admitted transfers. At ordinary expiry it stops
accepting requests and drains active transfers. The next transfer opens a
freshly authorized connection. Revocation and the original access deadline
still terminate active transfers.

Sandbox `svc:agent` and published ports have independent authorization.

During rollout, `remote_computer_services` projects Control and Network over
existing owner and member grants. A partial grant cannot enable a complete
service. Authorization changes update the existing rows so older readers see
the decision. A scoped approval link keeps `remoteConnectionApproval` and
adds `remoteService=control|network`. Installed iOS versions that ignore the
scope confirm device-wide access for the current recipient. Explicit denials
and longer grants are retained. Device management surfaces expose Control,
with Network available through the CLI and explicit requests.

### Chrome operations

Each Chrome session has a single signed Control operation. Web clients may
only request `chrome-profiles`. Both operations use the effective agent grant,
including its original deadline and revocation version. The API checks
`okouChromeExtension` and `node.chrome.v2` on issue and renewal. A Desktop
that has both system permissions advertises this capability after the
bundled Node acknowledges the local Native Messaging listener. The Node
closes active Chrome streams on ticket expiry even if the grant is longer.

After `opened`, frames contain a four-byte big-endian length and UTF-8 JSON.
The maximum request size is 64 KiB and the maximum reply size is 1 MiB.
`chrome-profiles` sends one array of profile summaries and ends. A `chrome`
stream starts with `tabs` for one profile, `action` for one operation, or
`bind` with its profile ID and
either an opaque tab handle or a request for a new tab. Binding pins the
stream to one connection generation. Updated extensions include `pageDriver: 1`
alongside `origin` and `background` in the bind reply. Older clients ignore
the extra field. A client requiring upstream form and click support rejects
a binding without it before exposing a page endpoint. Further frames are
method and parameter pairs with one outstanding request at a time. The extension reconstructs
supported actions on that tab. Closing the stream releases the debugger
without closing the tab. A reconnect requires a new binding.

The Native Messaging protocol version is 2. The API includes `chrome_run` in
the signed agent ticket for `svc:chrome`. The wire name is retained for installed
Nodes. Its value is an opaque, server-issued browser session UUID, stable
across renewals and independent of the agent principal. Credentials issued
before browser sessions carried the Run UUID in this slot until expiry.
The Node supplies it to the extension for both bindings and actions. A stream
label or caller-provided thread ID cannot authorize access to task state.

For a bound tab, the CLI may opt in to chunked snapshots and screenshots by
including `okouSnapshotChunks: true` in the `Accessibility.getFullAXTree` or
`Page.captureScreenshot` parameters. The
extension consumes the option locally. A complete native reply of at most
1,000,000 UTF-8 bytes keeps the ordinary single-response format. An older
extension ignores the option. Without opt-in, the size limit still applies.

For larger replies, the extension retains one filtered `{nodes}` snapshot or
`{data}` PNG screenshot per binding (up to 16 MiB of UTF-8 JSON) and returns
`{snapshotId, offset, total, chunk, done}`.
Each `chunk` encodes 384 KiB of bytes as Base64, except for the shorter final
block. The CLI requests the next block with `Okou.readSnapshotChunk` and
`{snapshotId, offset}` on the same stream. Offsets and totals count decoded
bytes. The CLI verifies the sequence and decodes UTF-8 only after receiving
the entire reply. Completion, a new snapshot or screenshot, navigation, release or a
60-second expiry discards the retained bytes. A failed read never resumes
against another document.

An action begins with `{kind: "action", profileId, op, args}`. Node assigns
a binding and pins it to this profile connection. The extension validates
the operation and fields before dispatch. A reply ends with `result` or
`error`, or includes one continuation in `next`.

| next       | Caller frame      | Meaning                                        |
| ---------- | ----------------- | ---------------------------------------------- |
| `wait`     | `{}`              | Poll the outstanding operation                 |
| `write`    | `{offset, chunk}` | Send base64 bytes at the requested byte offset |
| `read`     | `{offset}`        | Acknowledge bytes received and request more    |
| `download` | `{offset}`        | Acknowledge a completed Desktop file read      |

Actions use the existing Computer Control grant. Older protocol 2 extensions
can still return `approve` and poll with `{}` while their panel waits for a
decision. Only the offset and chunk pass through on continuations. The final
read includes a byte count. Closing a stream cancels the operation and frees
transfer state. The action channel cannot invoke arbitrary debugger methods,
supply executable code, or read a Mac path. Use `capabilities.get` to list
the available actions and their fields.

For a completed download owned by the run, `download` carries
`{download: {ref, path, size}}` from Chrome. The CLI verifies the requested
reference and opens a separate `svc:fs` ticket under Control for the same
device and endpoint. The extension rechecks the download on acknowledgement.
The CLI writes the output only after receiving a matching final size. It
does not print the Mac path.

## Session

### Handshake

The client sends `hello` on the control stream and waits for `welcome` before
opening target streams. On failure the node sends `error` and closes the link.

```json
{
  "type": "hello",
  "versions": [3, 3],
  "ticket": "<node ticket>",
  "client": { "kind": "web", "version": "8.943.1" }
}
```

`versions` is the inclusive `[min, max]` protocol range the client speaks;
`client.kind` is `web` or `cli`.

```json
{
  "type": "welcome",
  "version": 3,
  "endpointId": "<iroh endpoint ID>",
  "transportPath": "direct",
  "nodeId": "<device ID>",
  "kind": "desktop",
  "nodeVersion": "1.33.3",
  "services": ["svc:control"],
  "fsFeatures": [
    "stat",
    "entries",
    "mkdir",
    "remove",
    "rename",
    "writeNoOverwrite",
    "writeConditional",
    "fileVersion",
    "mkdirParents",
    "removeRecursive",
    "renameOverwrite",
    "transfer"
  ],
  "limits": {
    "maxStreams": 128
  },
  "sessionId": "<uuid>",
  "sessionHttp": true,
  "streamGrants": true,
  "ticketExp": 1767225600
}
```

`kind` is `desktop`, `standalone`, `android` or `sandbox`. The directory's
`hostKind` identifies the host independently of its connection category.
The `services` array contains one entry unless an Android host has no matching
handler, in which case it is empty. A device advertises `svc:control` or
`svc:network`. A Sandbox advertises its authorized service.

Android hosts register with `hostKind: "android"` and the operational
capabilities `node.tunnel.v3`, `node.v3.presence.v1`, and `node.service.v1`.
They use the standard owner Control (`exec` + `fs`) and Network (`forward`)
Run grants without desktop resources or interactive browser/owner sessions.

```json
{ "type": "error", "code": "ticket_expired", "message": "Ticket expired" }
```

Handshake error codes include `unsupported_version`, `ticket_invalid`,
`ticket_expired`, `wrong_audience` and `protocol_error`. After the Sandbox
validates an exact Agent or Context grant, a missing or cancelled publisher
returns `publication_unavailable`. A live target with a different publication
epoch returns `publication_stale`. TCP resolves targets per stream.

### Re-authentication

Before `ticketExp`, the client may send
`{"type":"reauth","ticket":"<new ticket>"}`. The new ticket must have the same
`aud`, `sub`, service and operations. For a temporary grant the signed subject includes the absolute
access deadline, since the session keeps its initial deadline on renewal.
The node answers `{"type":"reauthOk","ticketExp":n}` or an
`error` (the session stays usable until the old ticket expires). After
`ticketExp` the node rejects new target streams with `unauthorized`.
The client retires the expired session, lets existing operations finish
and authenticates a new connection for the next command.

### Optional Tunnel v3 relay updates

On a new device dial, the API may include `target.relayRegions`, a map from
authorized relay hostnames (including IP literals) to display region codes.
Clients keep this map for the session across ticket renewals. Match live hosts
by exact key and localize the code. Use a generic relay label for missing or
unknown regions. These labels have no effect on routing or authorization.

An iroh browser client may include `"watchRelay": true` in `hello`. After
`welcome`, a supporting computer sends `{"type":"homeRelay","host":"relay.example.org"}`
on the control stream for owner Control sessions with the `resources` operation.
The first notification reflects the current state. Later notifications follow
home relay status changes. A disconnected home relay has `"host": null`.
Only the hostname is sent. Clients dispatch notifications separately from
request replies, including during reauthentication.

Without the opt-in the host sends no updates. A client may never receive an
update from an older computer. The browser's selected QUIC path and its own
home relay cannot establish which home relay the computer uses.

### Draining

Before an upgrade or restart, the node sends a control message
`{"type":"goaway","reason":"upgrade"}`. It rejects new target requests
with `going_away`, lets existing streams finish and closes the link after
the last stream ends or 30 seconds elapse.

## Tickets

Tickets are compact JWS strings signed with Ed25519 by the API:

```text
base64url(header) "." base64url(payload) "." base64url(signature)
```

- Header: `{"alg":"EdDSA","typ":"okou-node-ticket","kid":"<key id>"}`.
- Payload:

| Field            | Meaning                                                                   |
| ---------------- | ------------------------------------------------------------------------- |
| `iss`            | Always `okou-api`                                                         |
| `aud`            | Device ID or Sandbox Thread ID                                            |
| `sub`            | Authorized subject, suffixed with `:<access_exp>` for time-limited access |
| `owner`          | Optional true for interactive sessions. Also adds `:owner` to `sub`.      |
| `access_exp`     | Optional absolute grant deadline in Unix seconds                          |
| `scope`          | One device or Sandbox service                                             |
| `iat`            | Issued-at, Unix seconds                                                   |
| `exp`            | Expiry in Unix seconds, at most 60 seconds for Sandbox tickets            |
| `jti`            | Unique ticket ID                                                          |
| `eid`            | Authenticated endpoint ID                                                 |
| `access_version` | Control and Network counters and optional sharing member ID               |
| `operations`     | Required operation allowlist for a device service                         |

- For standalone devices, the access subject is `<deviceId>` for the
  account that enrolled the device and `<deviceId>:member:<memberId>` for
  a shared member. Other targets use `<orgId>:<userId>`. Interactive stream
  grants use the same subject with the `:owner` suffix as their session.
- The signing key is derived by the API with HKDF-SHA256 from
  `SECRETS_ENCRYPTION_KEY` and the info string `okou-node-ticket-ed25519-<kid>`.
  Rotating the key means adding a new `kid`; the API publishes every active
  public key.
- Nodes fetch `GET /api/node-tunnel/keys` from their API origin
  (`{"keys":[{"kid":"v1","publicKey":"<base64url raw 32 bytes>"}]}`), cache it,
  and refetch at most once per minute when a ticket names an unknown `kid`.
- A node accepts a ticket only when the signature verifies, `typ` and `alg`
  match, `iss` is `okou-api`, `aud` equals its node ID, `exp` is later than the
  current time and `eid` matches its iroh endpoint.
- The API checks ownership or current sharing and organization membership
  for browser access. The host checks revocation versions and enforces the
  operation scope and any absolute grant deadline.
- Agent tokens (the CLI) need the `computer-use:shell:write` capability and a
  device authorized for the run, and may request device scopes.

## Device targets and operation payloads

| Target                | Service       | Operation   | Who              |
| --------------------- | ------------- | ----------- | ---------------- |
| `svc:resources`       | `svc:control` | `resources` | web, cli         |
| `svc:meta`            | `svc:control` | `meta`      | web, cli         |
| `svc:fs`              | `svc:control` | `fs`        | web, cli         |
| `svc:terminal`        | `svc:control` | `terminal`  | web stream grant |
| `svc:screen`          | `svc:control` | `desktop`   | web stream grant |
| `svc:exec`            | `svc:control` | `exec`      | cli              |
| `tcp://<host>:<port>` | `svc:network` | `tcp`       | cli              |

The `forward` permission grants `tcp` access to any TCP port reachable from
the device, including local, private network and public destinations. This also
applies to existing grants once the device upgrades. The CLI listens only on
`127.0.0.1`. For example, `okou remote pipe 8080 --remote-host printer.local
--remote-port 80 --device-id <id> --reason "Preview printer status"`
asks the device to resolve `printer.local` and connect to port 80. The target
uses an IPv4 address, a DNS name or a bracketed IPv6 address and a decimal
port from 1 to 65535. Omitting the host keeps the original `127.0.0.1` target.
Sandbox Network tickets are limited to literal `127.0.0.1` and require a
published port unless the ticket grants direct loopback access.

Each target stream begins with a request such as
`{"target":"svc:control","operation":"fs","reason":"Browse files"}`. Optional labels include
`reason`, `threadId` and `threadTitle`. The node answers with
`{"type":"opened"}` or `{"type":"error","code":"refused","message":"..."}`.
HTTP and Exec clients can send the request immediately after the stream
header. The client reads the acceptance or error before exposing response
bytes. Interactive clients wait for acceptance before sending data. TCP clients
wait for the result of the target connection. A QUIC FIN closes one direction.
A reset terminates the stream. The client and node use these error codes.

| Code               | Meaning                                               |
| ------------------ | ----------------------------------------------------- |
| `refused`          | Target connection refused or unknown target           |
| `timeout`          | Target did not accept within 10 s                     |
| `policy_denied`    | Ticket scope or client kind does not allow the target |
| `unauthorized`     | Ticket expired; re-authenticate                       |
| `too_many_streams` | More than 128 open streams                            |
| `going_away`       | Session is draining after GOAWAY                      |
| `internal`         | Unexpected node failure                               |

Except for `svc:terminal` and `svc:screen`, device service streams carry exactly one HTTP/1.1 request and its response; the node
sends FIN after the response. `tcp://` streams carry raw bytes.

### Interactive streams

A signed-in owner or current sharing recipient can open a desktop on a host
advertising `node.screen.v2`. A reconnect needs a new grant. For a stream
authorized by a ticket, the application protocol starts immediately after
`opened`. The screen codec has its own protocol version.

### Native video

The first application bytes from the node are ASCII `OKS2`. The browser sends a capability
byte (bit 0 AVC, bit 1 HEVC, bit 2 direct video). At least one video
codec must be offered. Bits 3–4 select the capture ceiling. Zero preserves
the legacy transport default, 1 requests 1920 × 1080, 2 requests 2560 × 1440 and 3
requests 3840 × 2160. Fit the source within both bounds without upscaling
or changing the host display. Bit 5 opts into display switching only when
`welcome.screenFeatures` includes `displaySwitch`. Bit 6 requires bit 5
and the advertised `videoFeedback` feature. Bit 7 requires bit 5 and
`desktopHandoff` (Mac). Keep unsupported bits zero.
The viewer defaults to 1080p and offers 1080p, 1440p and 4K. Changing the
ceiling requires a fresh desktop stream unless the host supports command 9
below. Bandwidth feedback never changes it.

A Mac admits one remote desktop at a time, including view-only mode.
Terminal and resource streams are independent. A legacy viewer can open an
idle desktop but cannot displace an existing viewer.

With bit 7 the viewer appends a device class byte to its flags (1 Mac,
2 iPhone, 3 iPad, 4 browser, 5 Android). These are display hints only.
Before the display header the node returns one byte:

- 0 means the desktop was idle. Continue to the header.
- 1–5 name the current viewer, 6 means another or legacy device. Keep
  the current viewer running until the newcomer explicitly confirms with
  byte 1. Close to cancel. A 60-second timeout or an intervening handoff
  invalidates the prompt. A successful replacement adds one byte before
  the header with the live privacy style (including off). Do not apply
  saved preferences over it.

The previous bit-7 viewer receives downstream kind 7 with a single device
class byte, then disconnects without automatic retry. No ACK is required.
The host retains its cover, releases held input, drains stale output and
renegotiates video. The new viewer uses its own authorization and clipboard.

The node replies with
big-endian u16 width and height, u8 codec (1 AVC, 2 HEVC) and u8 local
cursor support. Select only an offered codec. The Mac prefers HEVC over
AVC and Linux requires AVC. Close the session if no common codec is
available.
A direct session can request up to 3840 × 2160 at 120 Hz. Actual cadence
depends on display changes, refresh rate and encoder capacity.

Tunnel v3 carries video on this reliable stream. The browser sends a
big-endian u32 zero, followed by no offer. The node starts with the latency
probe. A nonzero offer length is a protocol error.

Inside the channel, each downstream packet has a u8 kind, big-endian u32
length and payload. Kind 0 probes unloaded latency, 1 carries a key frame
and 2 carries a delta frame (Annex B access units, 16 MiB maximum).
Kind 3 carries
a PNG cursor with two leading u8 hotspot coordinates, or a single zero
for the default cursor. Observers see the cursor in the captured image.

Upstream commands are 0 (acknowledge probe or decoded frame), 1 (u8 local
cursor enabled), 2 (u8 key down, u32 X11 keysym) and 3 (u8 button mask,
u16 x, u16 y), with multibyte fields in network order. In-stream video has
at most six unacknowledged pictures. Raw frames may be replaced before
encoding and decoded pictures before paint. Never drop encoded references.

On V3 the host sends the first key frame alone. Only its decode acknowledgement
opens the window for more pictures. The window holds one picture plus a
minimum round trip of pictures at the current cadence, up to the six-picture
limit. The host uses the selected iroh path's congestion window and excess
round-trip time to adjust encoder bitrate and cadence after the next decode.
Changing paths resets the latency baseline. The codec and capture ceiling
stay fixed for the session.

The V3 host selects mode V on the private helper pipe. After the first
picture, each G command permits one more encode of the latest raw frame.
Input processing continues while the encoder waits. These commands stay
local to the host.

With bit 6, downstream kind 5 carries one timed delta. Its payload is a
big-endian u32 access unit length, the access unit and enough trailing
zeroes to bring the body after the length to at least 28 KiB. Only the
access unit reaches the decoder. Measure from reading the length to
receiving the body, including padding. On decode, send command 7 with
the elapsed time in big-endian u32 microseconds in place of command 0.
Both commands retire one picture in FIFO order. A timed delta consumes
one ordinary picture credit.

The sender samples deltas of at least 8 KiB, at most one probe outstanding.
It normally waits 1.35 seconds between probes. A low sample schedules a
retest after 130 ms. Two low samples within 950 ms temporarily cap the
encoder budget at the higher reading. Ignore zero duration and buffered
reads at or above 90 Mbps. The cap expires after 2.7 seconds and clears
when the selected path or capture epoch changes.

The tunnel `welcome` advertises `resolution` and `clipboard`
in `screenFeatures` for screen sessions. These are baseline capabilities.
The browser uses `pixelScroll` to select the host's wheel input format.

- With `pixelScroll`, command 5 carries big-endian u16 x and y in frame
  pixels and signed big-endian i16 horizontal and vertical scroll distances
  in CSS pixels. Positive values scroll right and down. Linux uses the wheel
  button bits of command 3 for discrete scrolling.

Only coalesce adjacent unsent moves with unchanged buttons or adjacent
unsent pixel scrolls. Keep the newest position and sum both scroll axes.
Preserve button and key transitions in order.

An iroh relay sees routing metadata, sizes and timing. View-only mode
governs browser input and grants no authorization. Closing the stream
closes the helper pipes. Loss of Mac screen permissions ends active capture.

### Mac privacy screen

Only Mac hosts advertising `privacyScreen` accept these extensions, and only
on a desktop stream with display switching enabled. They share the existing
grant and revocation checks. During a handoff the helper and its local
cover outlive the old viewer, but the grant does not transfer.

- Command 8 takes a u8 style. Values 0 through 4 mean off, work, cloud,
  magnifier and solid black. The helper covers all local displays and filters
  its own windows out of the video. Enabling can restart capture with a fresh
  epoch and unchanged selection count.
- Downstream kind 6 carries two bytes, the actual style and an event. Events
  are 0 for applied, 1 for unavailable, 2 for local exit after locking and 3
  for lock failure with the cover retained. No decode acknowledgement is
  required. The viewer accepts a new catalog and sends its ready command
  even while waiting for privacy confirmation. The host confirms activation
  only after the panels are visible and filtered capture has started. If
  activation fails, the host reports unavailable and resumes ordinary video
  with a fresh epoch. The viewer saves only confirmed choices.
- Command 9 takes a u8 ceiling from 1 through 3 using the capability byte's
  resolution codes. It reselects the active display with a new epoch and one
  selection increment. The viewer releases held input and returns to view-only
  mode. The capture helper and its windows survive this change.

### Display switching

A desktop grant lets the owner or current sharing recipient select one
authorized display. Switching keeps the same session, grant and revocation
checks. A Wayland portal offers only the sources approved for that session.
Adding another source outside that grant requires reconnecting for consent.
The portal grant supplies logical input coordinates. If the source changes
pixel dimensions or its aspect ratio conflicts with the grant, the helper
stops input and ends the stream. Reconnect to obtain a fresh mapping.
Without bit 5 the initial geometry stays fixed and no extension packets
or commands are sent.

With bit 5 the host sends downstream kind 4 after the probe, after every
selection and whenever the authorized display list or mapping changes.
It contains the following big-endian fields, with no padding.

| Field        | Format                  | Meaning                                                                             |
| ------------ | ----------------------- | ----------------------------------------------------------------------------------- |
| Epoch        | u32                     | Starts at 1. Increments on every selection or change to the active capture mapping. |
| Selection    | u32                     | Number of SELECT commands processed, initially zero.                                |
| Active       | u32                     | Active display ID or zero when paused.                                              |
| Capture size | u16, u16                | Encoded width and height within the negotiated ceiling, both zero when paused.      |
| Displays     | 0–64 records of 9 bytes | Nonzero u32 ID, u16 logical width, u16 logical height, u8 primary flag (0 or 1).    |

Display IDs are unique within the stream and retired on removal. The
payload length is 16 + 9 × the record count. A catalog-only update keeps
the epoch, decoder, selection and input mapping intact. On loss of the
active source, release held input and pause until an explicit selection,
even when a single display remains.

- Upstream command 4 (SELECT, u32 ID) requests a listed source. A target
  that has disappeared leaves the previous source selected if still present.
  Each request gets a fresh epoch, including stale requests. The viewer
  stops input on selection and ignores superseded responses.
- Upstream command 6 (READY, u32 epoch) follows retirement of the previous
  decoder and its outstanding acknowledgements. Send it once for a new
  active epoch after processing all pending selections. The host ignores
  stale READY commands and gates capture and input until a matching READY.
  This ordered boundary retires earlier frame credits and resets pacing.
  The first picture must be a key frame with decoder parameters. Enable
  input only after the replacement picture is displayed, retaining view-only
  mode. Display packets do not consume picture credits.

With bit 6 the host can extend the periodic key-frame interval to 30
nominal seconds. On a decoder error or 750 ms without output while pictures
are pending, the viewer sends one SELECT for the active source. It pauses
input and discards old pictures without ACK until the matching epoch.
READY reclaims outstanding credits. Reuse the canvas and reset the decoder
only for an unchanged source and size. Recreate a closed decoder. A failed
replacement key frame or a 10-second recovery timeout ends the stream.

### Clipboard

The browser opens a second `svc:screen` stream on the same Control session
only while controlling the desktop. It supplies
`"authorization":{"desktop":"<active desktop grant ID>"}`. The host accepts
this ID only while the corresponding desktop is running. This opens no new
capture and requires no separate API call. At most one clipboard helper runs
per capture. Closing the primary stream or revoking screen access ends the helper
and removes its private staging directory.

Each message has a u8 kind, a big-endian u32 body length and the body.
All integers below are big-endian. The browser sends one request at a
time. A new host copy invalidates earlier offers and cached generations.

| Kind   | Direction       | Body                                                                      |
| ------ | --------------- | ------------------------------------------------------------------------- |
| 1      | Either          | Nonempty UTF-8 text, up to 1 MiB                                          |
| 2      | Either          | PNG, up to 16 MiB                                                         |
| 3      | Host to browser | Single file offer with u32 ID, u32 size and UTF-8 basename (1–255 bytes)  |
| 4      | Browser to host | u32 offer ID requested by the user                                        |
| 5      | Browser to host | u8 basename length, UTF-8 basename and up to 64 MiB of file data          |
| 5      | Host to browser | Requested file bytes matching the offered size, up to 64 MiB              |
| 6      | Host to browser | Four-byte generation confirming a successful write or validation          |
| 7      | Host to browser | Empty, request failed                                                     |
| 8      | Host to browser | Empty, clipboard changed                                                  |
| 9, 11  | Host to browser | Empty, ready for Command-V or Control-V respectively                      |
| 10, 12 | Host to browser | Empty, suspended or unavailable respectively                              |
| 13     | Browser to host | Four-byte generation to validate before pasting an already committed item |

Only inject the paste shortcut after kind 6, while the control surface
still owns focus. A drop stages a file and waits for a separate paste
action. A file offer transfers no file bytes until requested. Cancellation
closes only the clipboard stream. Never log clipboard contents or paths.

Do not export the initial clipboard at connect or unlock. Skip sensitive
platform markers. Only share new copies on an unlocked macOS console or
an active unlocked X11 user session. The login screen has no clipboard.
Browser focus synchronization requires previously granted read permission
and excludes file transfers.

## HTTP services

Each HTTP stream carries one request under the session's signed operation.
The host advertises `sessionHttp: true` so older clients omit per-request
Bearer tokens. Current clients always rely on the session. The host checks
that the route matches the operation and the ticket is still valid when the
request arrives. A request header cannot grant a different operation.
`X-Okou-Reason`, `X-Okou-Thread-Id` and
`X-Okou-Thread-Title` label the Desktop Logs record (see Activity Log);
`traceparent` is propagated to logs. Errors use
`{"error":{"code":string,"message":string}}` with codes `bad_request`,
`unauthorized`, `policy_denied`, `not_found`, `permission_denied`, `conflict`,
`precondition_failed`, `unsupported` and `internal`. The file service can also
include a machine-readable `error.reason`.

### `svc:meta`

- `GET /v1/meta` → `200`
  `{"nodeId","kind","os","arch","versions":{"node":string,"desktop":string|null},"services":[...],"permissions":{"accessibility":bool,"screenRecording":bool}|null,"workspaces":[{"id":string,"path":string}]}`
- `PUT /v1/meta/workspaces` with `{"workspaces":[{"id","path"}]}` → `204`.

### `svc:resources`

Nodes advertising `node.resources.v1` serve `GET /v1/resources` on this
read-only tunnel target. A single JSON snapshot is the default. With
`Accept: text/event-stream`, the node sends an initial JSON data event,
then changed samples or keepalive comments every second. Disk and GPU
readings refresh every five seconds. Readers share a machine sample.
The node keeps no history and sampling stops when there are no readers.
File access and legacy grants do not imply the agent's `resources` permission.
The directory returns its action and expiry in the optional `resourcePolicy`
field alongside `services`, keeping the service names understood by installed
clients stable.

Capacity and memory fields are bytes. The device reports upload (`tx`) and
download (`rx`) in bytes per second across interfaces, excluding loopback.
Idle percentages are 0–100. Node process CPU uses one core as 100%. Disk
figures refer to the home volume. GPU and disk data
can be missing. For path and relay information use the live QUIC statistics
and home relay updates from the control stream.

### `svc:fs`

File paths use `/` separators and belong to the selected node. Use the paths
from the directory picker as returned. Resolve search hits relative to the
requested workspace. On Android, `~` and `/` refer to a virtual root of shared
folders. The first component below that root is a mount ID. The phone resolves
each path and checks the selected folder and persisted URI access when the
request starts. Each new HTTP request, including a page or search, checks
current grants. If the client stops receiving a response (QUIC `STOP_SENDING`),
the phone cancels that request even during a provider lookup. Finishing the
request body alone leaves the response open. The phone handles session
cancellation and provider errors without polling permissions on each block, entry
or commit. Removing a folder in the app, making it read-only during a write,
or stopping the host cancels affected work. If only Android revokes access,
an already-open descriptor can remain usable until the provider reports a
failure, the host observes the change or the request ends.

The optional `welcome.fsFeatures` string array advertises `stat`, `entries`,
`mkdir`, `remove`, `rename`, `writeNoOverwrite`, `writeConditional`, `fileVersion`,
`mkdirParents`, `removeRecursive`, `renameOverwrite` and `transfer` independently for sessions
with file access. Ignore unknown flags. Require the matching flag before using
an extension, regardless of host kind or version. Absence leaves list, search,
read and ordinary PUT available. The flags describe protocol support. Every
request and page still needs current access under the same Control grant.

Use `/`, `~`, `~/` or a path starting with
`/` or `~/` followed by nonempty components. List, search and entries accept one trailing
slash on a directory. Names retain their whitespace. Decoded paths must be
valid UTF-8 and cannot contain NUL or the components `.` and `..`. A picker
or search skips names it cannot represent as UTF-8 and marks the scan
incomplete. Storage-specific name and depth constraints still apply.
PUT and POST require a single value for each target (`path` or both
`source` and `destination`). Duplicate targets, invalid paths and wrong
entry types return `400 bad_request`. Inspect `error.reason` for `not_directory`
or `is_directory`. A reported space or quota limit returns
`507 insufficient_space` with the same reason. Missing entries normally
return `404 not_found`, denied access
`403 permission_denied` and ambiguous names, occupied destinations and
nonempty directory removal `409 conflict`. Unknown routes or methods return
`405 bad_request`. A recognized operation whose guarantees storage cannot
provide returns `501 unsupported`. The Android virtual root and mount roots
cannot be changed. A read-only selection rejects all mutations, including
moves into or out of it.

For `409 conflict`, inspect `error.reason` when present. An occupied name
returns `already_exists`, a nonempty directory returns `directory_not_empty`
and duplicate document names return `ambiguous_name`. Restart enumeration
on `stale_cursor`. Recheck the directory on `directory_changed` or
`active_upload`. A rename that cannot replace the target safely can return
`invalid_replacement`. Clients must tolerate older peers omitting the reason.

Hosts track active uploads until publication or cleanup. Recursive removal
stops at a reserved upload name (`.okou-tmp-<UUID>` on native hosts,
`.okou-upload-<UUID>` on Android). An active transfer returns `active_upload`.
A file without a matching live transfer returns `staging_conflict`. Leave
that file in place for local inspection. Its name and age cannot establish
ownership.

- `GET /v1/fs/stat?path=%2Fwork%2Fnote` → `200` with
  `{"path":"/work/note","name":"note","kind":"file","size":0,"modifiedAt":1767225600000,"readOnly":false}`.
  Kinds are `file`, `directory`, `symlink` and `other`. Size is in bytes
  and modification time in Unix milliseconds. Unknown values are `null`.
  `readOnly` reports known restrictions. Android includes both folder access
  and the provider's write flag for a regular file. A false value never
  guarantees that a particular mutation will succeed.
- `GET /v1/fs/entries?path=%2Fwork&limit=100` → `200` with
  `{"entries":[{"path":"/work/note","name":"note","kind":"file","size":null,"modifiedAt":null,"readOnly":false}],"nextCursor":null,"incomplete":false}`.
  Lists one level in wire-path order, including hidden and ignored files,
  empty folders and links. Stat and entries do not follow final links. Private
  upload names are excluded and set `incomplete` to true. Listing metadata
  comes from the scan, without a stat per child. Use each returned path verbatim, including for same-named
  Android mounts. On native hosts each page requires both read and search
  (execute) permission on the directory so the returned paths work with `stat`.
  - `limit` defaults to 100 and accepts 1 through 200. Pass the opaque
    `nextCursor` as `cursor` with the same path on the next request. A
    malformed cursor returns `400`. Every page checks live access. Revoked
    access returns `403`. Omit `cursor` to start a fresh scan.
  - A host can reuse a sorted window for up to 15 seconds after checking
    the local directory identity and change times. Native directories without
    a reliable change stamp and the Android virtual root rescan on each page.
    Metadata reflects the scan. Use `stat` for current details.
  - For Android folders without a reliable change stamp, `nextCursor`
    automatically continues the same snapshot within a window. It can omit
    new entries and show deleted entries, previous names or previous types.
    The snapshot lasts up to 15 seconds from the scan. Reading a page does
    not extend its lifetime. Expiry, eviction, replacement or a different
    directory identity returns `409 stale_cursor`.
  - At a window boundary the host rescans the full directory before resuming
    after the last key. A different path or a change to names or entry types
    detected on any rescan returns `409 stale_cursor`. Restart without a
    cursor in that case. Changes to file size or modification time alone
    do not invalidate the cursor.
  - `nextCursor: null` ends pagination. Only `incomplete: false` on a
    finished scan means all entries were returned. A scan can omit
    unrepresentable or ambiguous names. Native hosts also omit paths that
    exceed the system length limit after expanding `~`. Android checks for
    duplicates across the entire provider cursor. A partial provider result
    cannot establish uniqueness. The phone enforces its 32-component depth
    limit including the mount.
- `POST /v1/fs/mkdir?path=%2Fwork%2Fout` → `201` with directory metadata.
  The default creates exactly one new directory under an existing parent.
  `parents=true` requires `mkdirParents`, creates missing ancestors and
  returns `200` with the same metadata shape if the directory already exists.
- `POST /v1/fs/remove?path=%2Fwork%2Fnote` → `204`. Remove one file or empty
  directory. Only `recursive=true` with `removeRecursive` requests removal
  of an entire directory tree. Never escalate a conflict to recursive
  deletion. Native hosts unlink a final symlink itself and do not descend
  through links. During recursive removal they check that the requested
  path still names the open directory before each deletion. A detected
  move or replacement stops the operation with `409 directory_changed`.
  The last check and deletion are separate system calls. Android deletes
  through SAF `deleteDocument`, checking that a directory is empty before
  non-recursive removal (leaving only the inherent SAF TOCTOU window with
  external writers) and verifying each child's delete flag and tree boundary
  during recursive removal.
- `POST /v1/fs/rename?source=%2Fwork%2Fnote&destination=%2Fwork%2Fout%2Fnote`
  → `204`. Move or rename one entry within the same filesystem or SAF tree.
  Never fall back to copying and deleting. An occupied destination returns
  `409` by default. `overwrite=true` requires `renameOverwrite` and only
  accepts regular files; existing targets must have matching owner, group and
  mode and no unsupported access rules. Never merge or replace directories.
  Android uses SAF `renameDocument` and `moveDocument` within the same tree,
  omits `renameOverwrite` from `fsFeatures`, and returns `501 unsupported`
  for `overwrite=true` and cross-tree moves.
- Each POST option defaults to `false` and accepts a single `true` or
  `false`. Check the specific extended feature before opening a stream
  with `true`. Do not retry as the basic operation. Creating ancestors and
  deleting trees can stop partway through on error or cancellation. Earlier
  changes persist. A failed operation reports `error.partial: true` when
  the host has confirmed at least one change. The flag is omitted otherwise.
  Re-enumerate after partial progress or a lost response.
- `GET /v1/fs/list?path=` → the directory listing shape of the legacy
  `/directories` endpoint. An omitted or empty path selects home. The picker
  omits dot directories and keeps explicitly shared mounts by ID. It sorts
  the scanned candidates by lowercased display name, exact name and path,
  then returns at most 200 directories. `truncated` indicates omitted results
  or an incomplete storage scan. Android examines up to 4,096 directory
  candidates per folder.
- `GET /v1/fs/search?workspace=&q=&limit=` → the result shape of the legacy
  `/files/search` endpoint. `workspace` is the workspace root path (absolute or
  `~` / `~/...`, expanded against the node's home directory; a chat thread
  workspace is `{deviceId, path}`), so search works on nodes without a
  workspace mapping. The only response fields are `items` (each with `path`
  and `kind`) and `truncated`. A limited result can be complete. The flag
  describes an incomplete scan and persists across queries on that index.
  - Desktop and Android use the same Rust index and Desktop `@` ranking,
    including fuzzy matching. Search covers filenames and paths. Directories
    appear only as ancestors of accepted files. At Android home, search by
    display name and resolve hits using their distinct mount IDs.
  - Both honor readable project `.ignore` and `.gitignore` files, including
    nested rules. A matching `.ignore` rule takes precedence over
    `.gitignore`. Within each type the nearest matching file wins. Both
    skip lines with invalid UTF-8, keep valid patterns before and after
    them and mark the scan incomplete.
    Android sees only rules exposed inside granted trees. A provider can
    hide a rule file entirely. Android skips a listed rule file and marks
    the scan incomplete if its name is ambiguous, reading fails or its
    contents exceed the remaining 64 KiB scan budget. This also applies to
    rules in parent directories. If a folder is still loading or unavailable
    during traversal, Android skips that subtree and marks the scan
    incomplete. This includes mounts below virtual home. An unavailable
    requested workspace or an access denial fails the request. Desktop checks
    read access to the workspace directory even on a cache hit. It also
    checks ancestor rules at the target of a directory link. After project
    rules, desktop honors local Git exclusions and then global Git
    exclusions. It reads `info/exclude` from the repository's Git directory
    or the common directory of a linked worktree. Relative `gitdir` and
    `commondir` paths resolve from the directory containing each pointer.
    Walker errors and unreadable or malformed project rules mark a scan
    incomplete even when some files still match. This includes a broken
    link to a rule file. To avoid blocking on a pipe or device in place
    of a rule file, native nodes skip the affected subtree. A special rule
    file at the workspace root or in an ancestor yields an empty,
    incomplete result.
  - Snapshots stay in memory for up to five desktop workspaces or two per
    Android host. After 30 seconds desktop refreshes in the background and
    Android rebuilds on the requesting transfer. Android rechecks current
    grants on every search and invalidates snapshots on grant changes and
    session end. Scans stop at 4,096 entries, 128 directories or 32 path
    components including the mount.
- `GET /v1/fs/read?path=` → streamed file body (absolute or `~` / `~/...`);
  supports one byte range (`bytes=a-b`, `bytes=a-` or `bytes=-n`) with `206`
  and `Content-Range`. Duplicate, multiple or unsatisfiable ranges return
  `416`. If the opened file has no known length, a full read streams to EOF
  without `Accept-Ranges` and a range request returns `416` without
  `Content-Range`. Full and partial reads of a local regular file return
  the same opaque `X-Okou-File-Version` for that revision. A stream without
  a local version omits the header. Native hosts return `501 unsupported`
  when a file reports zero length but yields data, as some Linux procfs
  files do.
- With `fileVersion`, pass one nonempty `expectedVersion` query parameter to
  GET read or PUT write. Use the exact unquoted response token. Check the
  feature before opening a stream, even if the peer supports `writeConditional`.
  A changed or missing file returns `412 precondition_failed` with
  `error.reason` set to `version_mismatch`. A read without a verifiable
  local version returns `501 unsupported`.
  - For segmented reads, send the first response's version on every
    subsequent range. The host checks the opened descriptor before range
    selection. On a mismatch, discard the earlier segments and restart.
  - On save, the host checks the destination immediately before atomic
    replacement and serializes this step with competing PUT replacements.
    Read the current file before editing again after a mismatch.
  - The version is derived from device, inode, size, modification and
    change times on the open file. This provides optimistic concurrency
    control. Coarse timestamps can hide a same-size edit. An external
    writer can change the file during a read or between the final check
    and rename. The token provides no content checksum or snapshot.
- `PUT /v1/fs/write?path=&overwrite=false` requires `writeNoOverwrite`
  **before opening the upload**. It commits only if the destination is still
  absent. An occupied name returns `409`, even if it appeared mid-transfer.
  Never probe by writing or retry as ordinary PUT.
- `If-None-Match: *` on PUT requires `writeConditional` before opening the
  stream. It uses the same atomic create-only operation. An occupied name
  returns `412 precondition_failed` with reason `already_exists`.
- Choose at most one of `overwrite`, `expectedVersion` and `If-None-Match: *`
  for PUT. Repeated or unsupported conditions return `400`. This includes
  `If-Match`, `If-Range` and conditional requests to other routes.
- `PUT /v1/fs/write?path=` → streams the body to a temporary file in the target
  directory (absolute or `~` / `~/...`). Only a complete upload can be
  committed by atomic rename (`204`). The default and `overwrite=true`
  create or replace a file. Other boolean spellings are invalid. The host
  returns `X-Okou-File-Version` when it can sample the committed descriptor
  after rename. A missing header leaves the write successful. Read-only
  folders reject writes.
  Desktop and standalone nodes allow links in parent directories. If the
  destination itself is a link or another non-regular entry, the upload
  fails with `400 bad_request` before rename.
  Replacement preserves ordinary permission and executable bits. Refuse
  replacement if ownership or access restrictions cannot be preserved.
  Android stages uploads in app-private cache so cancelled, disconnected, or
  revoked uploads never truncate existing files or leave temporary files in
  shared folders. On commit, Android creates exact-named SAF documents
  (cleaning up provider collision renames and MIME-suffix drift) or overwrites
  existing documents in place (`wt`, or `rw` with `fstat` verification before
  truncation when `expectedVersion` is supplied). Because SAF has no atomic
  replace primitive, a crash or out-of-space error mid-copy after truncation
  can leave a partial overwrite and reports `error.partial: true`. Cancelling
  before commit discards the private staged file.

Every committed change, including partial progress on a failed operation,
invalidates affected search snapshots and directory windows. This covers
both sides of a move, aliases, inherited ignore rules and Android home.
The next affected search rebuilds its index. Older scans cannot repopulate
the cache after invalidation.

Native uploads may preserve windows for other directories and search
snapshots that do not depend on the pinned destination directory. Android
may preserve independent local folder selections. Unknown relationships
require invalidation. Reuse never extends a window's lifetime or replaces
live access and directory checks.

Desktop nodes also expose read-only Git review under the same FS grant.
`path` is the project's directory (absolute or `~` / `~/...`). File paths are
relative to that directory, even for a project inside a larger repository.

- `GET /v1/fs/git/summary?path=` → `{branch, oid, count}`. Counts changed
  paths once each, including untracked files, without sending their names.
  The detail list limit does not apply to this count. Optional
  `lines: {additions, deletions}` reports net working-tree changes against HEAD
  within the directory, including new text files. Binary changes contribute
  no lines. If line stats are unavailable (older node, conflicts, or the
  size or time budget is exceeded), the file count remains available.
- `GET /v1/fs/git/status?path=` → `{branch, oid, files: [{path, xy}]}`.
  A detached HEAD has a null branch. The short oid may be null before the
  first commit. Status uses porcelain v2 XY codes and `??` for untracked files.
  Renames appear as delete/add pairs. Submodules are ignored.
- `GET /v1/fs/git/diff?path=&file=&kind=` → `{text}` containing a unified
  patch for one staged, unstaged or untracked file.
- `GET /v1/fs/git/file?path=&file=` → `{text}` for one UTF-8 working copy file.

Reads time out after 10 seconds and reject output above 512 KiB or 1,000
status entries. A 422 includes a reason such as `not_repository` or `too_large`.
Older nodes can return 404 or 405. The client can keep showing the folder basename.

The public CLI uses rsync over `svc:exec` for devices. Thread transfers
and the internal `okou remote __fs` commands use `svc:fs` with an exact
destination path. Files and directories use one upgraded stream
(`okou-transfer/1`). Android needs only the file service.

#### Large-file compression

`okou-transfer/1` splits each pure-`copy` file larger than 8 MiB into consecutive
1 MiB chunks. The last chunk can be shorter. Derive each chunk's logical length
from the remaining file size.

Encode each chunk independently. For chunks of at least 4 KiB, send a
four-byte big-endian payload length followed by the payload. A length equal
to the logical length means raw bytes. A smaller positive length means a
Zstandard frame. Send a tail below 4 KiB as raw bytes without a prefix.
Count length prefixes as control bytes.

Reject zero or oversized lengths. Bound decoding by the logical length
and require that many output bytes. Stage at most two chunks in flight so the
receiver can overlap reading and decompressing chunk `i+1` with writing chunk
`i` to the unpublished stage. A bad or incomplete chunk aborts and removes the
stage before commit. The sender verifies the source and commits once per
transfer batch.

#### Adaptive block reuse

`okou-transfer/1` builds BLAKE3 block reuse directly into the protocol. Only the
receiver needs random access. For each readable, writable regular destination,
use rolling block signatures if both files are at least 4 KiB and the raw
signature is strictly smaller than one quarter of the offered size. Smaller
equal-length files can use a whole-file digest. New files and write-only
destinations require only the source bytes. A sequential sender can match a
receiver's signatures in one forward pass.

Derive a deterministic power-of-two block size from the basis length: start at
1 KiB, double toward `2 * isqrt(basis_size)` up to 128 KiB, and double further up
to 4 MiB if needed so every basis has at most 65,536 blocks. Each signature
starts with a one-byte tag. All integers are big-endian.

- Tag 0 has no body. A missing basis after the reuse decision, such as a
  write-only or non-seekable handle, requests literal data.
- Tag 1 carries `[basis_size: u16][BLAKE3: 32 bytes]` for an equal-length
  file smaller than 4 KiB.
- Tags 2 and 3 carry `[basis_size: u64][block_size: u32][block_count: u32]`.
  For equal lengths, the receiver may send tag 3 (adding the 32-byte whole-file
  BLAKE3 digest immediately after this header) or tag 2 (omitting the whole-file
  digest when earlier batches in the transfer were modified). Both forms then
  carry `block_count` entries of `[weak: u32][strong: 8 bytes]`. The weak
  checksum is Adler-like and the strong digest is XXH64 (seed 0). The final
  block can be shorter than `block_size`.

Before each delta payload, the receiver sends one length-prefixed signature
frame using the tunnel's `[frame_len: u32][body]` framing: a signature body is
`[raw_len: u32][wire]` (1 B to 2.5 MiB raw, Zstd-compressed when smaller; because
`raw_len <= 2.5 MiB`, its first byte is always `0x00`). A receiver failure uses the
standard JSON failure receipt (`{"failed":{"code":"…","message":"…"}}`, first
byte `{`). During packed reuse the previous batch's `"committed"` receipt (first
byte `"`) can arrive before the signature. Closing the stream during signature
computation cancels the scan.
The sender validates each signature against the offered size and cost rule.

Delta instructions use two opcodes:

- `0x01` (`CopyBlocks`): `[start_block: u32][block_count: u32]` (`count > 0`,
  `start + count <= block_count`).
- `0x02` (`Literal`): `[len: u32][bytes]` (`1 <= len <= 1 MiB`).

For files larger than 8 MiB, the sender streams delta chunks framed as
`[raw_len: u32][wire_len: u32][wire]` (each chunk up to 1 MiB + 64 KiB raw,
Zstd-compressed when smaller), terminated by `raw_len == 0` and a 32-byte
end-to-end BLAKE3 digest of the complete target file. For packed batches up to
8 MiB that include at least one reuse file, the receiver sends the concatenated
signatures for all reuse files in batch order. On native filesystems, up to
four workers each open one basis file at a time and share an 8 MiB cache for
complete basis files in traversal order. The sender sends one packed frame
`[raw_len: u32][wire_len: u32][wire]` (1 B to 9 MiB raw, Zstd-compressed when
smaller) containing each `copy` file's raw bytes and each `reuse` file's
tagged result in traversal order. Tag 0 means a matching whole-file digest,
tag 1 carries `[op_len: u32][ops][digest: 32]` and tag 2 carries the offered
number of literal bytes.

The receiver verifies every block reference against the basis signature, checks
the exact reconstructed byte length and 32-byte end-to-end BLAKE3 digest over
the actual written bytes, rechecks the basis `FileVersion`, and publishes only
after receiving `"commit"` with the usual destination `IfVersion` checks.

#### Native file transfer

Desktop, standalone and Sandbox hosts advertise `transfer` in `fsFeatures`
for authorized file sessions. Android advertises it when the embedded
file handler supports file transfers.
Open one authorized `svc:fs` stream and send HTTP/1.1 `POST /v1/fs/transfer`
with `Connection: Upgrade`, `Upgrade: okou-transfer/1`, and a JSON body of at most
64 KiB such as `{"direction":"upload","path":"~/project"}` (for a file, symbolic
link, or directory). Use `download` for the reverse direction. Require the `transfer`
feature and a matching `101 Switching Protocols` response. No query options or
HTTP preconditions apply. Each control record uses the tunnel's four-byte
big-endian length and up to 64 KiB of UTF-8 JSON. Each endpoint uses an exact
path without a trailing slash, and the local path stays local. The parent must
already exist. A directory merges its contents into that path and keeps
unrelated children. Pin the destination parent and record the current root
before requesting a download or accepting an upload. The first offer must not
redirect the copy to a different parent, merge into a replaced directory or
overwrite an edit made during negotiation. Inspect child destinations as their
batches arrive.

On Android the exact path names a shared folder or one of its descendants.
Look up the requested root by name and share one complete sibling listing
for the children of each traversed directory. After directory creation,
resolve only the new child names. Budget 32 MiB across open directories,
counting each retained listing or manifest name as its UTF-8 length plus
48 bytes. Release the directory's budget on exit. Reject
ambiguous names, incomplete listings, symbolic links and unsupported
replacements. A provider download offers up to 255 entries and one data
batch per window. Stream listed lengths directly and verify the byte count
at EOF. When neither the listing nor the descriptor supplies a length,
measure that one stream in an unlinked private file and reuse it for any
digest and copy. Coarse or missing timestamps require content comparison
before a skip. Android uploads directly into any writable SAF folder using
provider document operations and private cache staging for files larger than
8 MiB. Each commit authorizes publication of its files and creation of missing
parent directories via SAF `createDocument`, verifying exact document names
and rejecting concurrent collisions. For delta reuse, Android passes a
detached SAF read descriptor (`detachFd`) directly to the native receiver when
the document is a seekable regular file, falling back to literal transfer
otherwise. At the window's last commit, verify or create empty directories
closed in that window. Preserve unrelated children. A read-only file can be
skipped on a match; writes to read-only files are rejected before streaming
content. Because SAF provides no portable API to set modification times,
Android does not preserve source `mtime`: repeat uploads of identical files
use whole-file reuse (`PACKED_UNCHANGED`), verify the target is
unchanged, and skip rewriting the file. SAF supplies no portable Unix mode or
directory time contract. A failed batch can leave already published entries in
place. Report the error without replaying the operation.

#### Desktop, standalone and Sandbox storage

Native endpoints share a process-wide descriptor budget derived dynamically from
the process soft file descriptor limit, reserving headroom for sockets and
non-transfer services across every limit tier
(`clamp(rlim_cur - max(floor(3 * rlim_cur / 8), 32), 16, 512)` — yielding `512`
shared transfer slots at `>= 1,024` descriptors, `160` at `256`, and `80` at
`128`). The receiver requests up to `18` directory slots per transfer on
Linux or `32` on other native hosts. For buffered writes, it also requests
up to `56` staging slots on Linux or `32` elsewhere. Under contention, the
pool can grant a smaller lease or make the receiver wait for another local
operation to release its slots. Leases never span network I/O.
During manifest inspection the receiver drops transient subdirectory scan
handles on `"leave"` and between windows rather than retaining verification
handles across network round trips. At commit time, both endpoints group
skipped-file checks by directory and open at most one transient read-only /
`O_PATH` (`O_NOFOLLOW`) directory descriptor at a time for directories with
multiple skipped entries, verifying the directory identity or version before
checking each child and closing it before moving to the next directory.
Unchanged existing directories whose modification times already match the offer
recheck their identity and version at commit without reopening a write
descriptor. New directories and existing
directories requiring mutations open lazily during descriptor-bounded
publication waves—rechecking each existing directory's identity and full
version before writing—stay pinned through their writes and permission cleanup,
and close bottom-up as soon as their last operation finishes.
The native filesystem sender keeps only directory cursors for the current traversal stack.
During packed reuse, up to four workers can each open one source file at a
time. Extra workers on both endpoints use only spare descriptor slots.
Other reads open at most one source file or transient verification directory
at a time. A nonempty regular file can be skipped by precise metadata even
without read access.
The sender needs a reliable byte count: probe reported zero lengths for EOF
before offering the file, rejecting non-empty zero-length sources as
unsupported. For every digest or copy, open without following a replacement
link and verify the open file against the offered version before reading. A
denied read fails the transfer.

After upgrade the source streams the manifest in depth-first order. Each
manifest frame starts with a four-byte big-endian compressed length followed
by a Zstd frame containing up to 64 KiB of UTF-8 JSON. Bound the compressed
length by `ZSTD_compressBound(65536)` before allocating. Enforce the decoded
limit during decompression, even for frames without a content size.

Each array contains 1 to 256 entries. Continue without waiting for a reply
while the last array contained exactly 256 entries, the window has fewer
than 8,192 entries and the root directory is still open. A short array ends
the window, including when the next entry would exceed the decoded size.
Reject frames exceeding the frame or window entry limits before preparing
them, and reject depth, name, or attribute errors during manifest preparation
before requesting file data or mutating the destination.
Offered file sizes do not limit the manifest.

Files and directories carry a name and `[size, mtime, mtimeNs, mode]`. Size is
the unsigned byte count. Modification time uses signed whole Unix seconds and a
nanosecond fraction from 0 to 999999999. The source must supply `mode` as an
integer from 0 to 511 containing only the nine ordinary Unix permission bits
(493 represents octal `0755`); never send special bits, ownership or access
control lists.
A link contains a name and literal UTF-8 target. The string `"leave"` closes
one directory. A decoded manifest for a directory with a file and a link
looks like this.

```json
[
  { "directory": ["", [0, 1710000000, 0, 493]] },
  { "file": ["notes", [3, 1710000000, 12, 420]] },
  { "link": ["alias", "notes"] },
  "leave"
]
```

Use the empty name for the root only. Other names are single UTF-8
components. Reject dot segments, reserved staging names, duplicates,
special files and incomplete scans. On macOS compare lowercase NFC names for
duplicates, even on case-sensitive volumes. Preserve the original spelling
when creating each entry. Limit nesting to 64 directories and account at
most 32 MiB for names in open directories. Include dotfiles and
empty directories. Never descend through child links. Create a symbolic link
only if its name was absent at inspection and is still free at commit. Skip
an existing link only if its version and literal target still match. Reject
other conflicts. Source hard links are copied as independent files. A source
enumeration failure can send `{"scanError":"…"}` in the next compressed
manifest frame in place of the array. EOF before the root is complete
indicates interruption.

Reject known destination conflicts before requesting any file data for the
window. This includes a link offered over a non-link or a different literal
link target. Reject a copy or reuse that would replace a read-only file or
replace two names for the same destination inode in one window. Replacing
either name can change the other name's version. Check these rules again after
digest comparison, counting only copies and reuses. Skips are allowed. Recheck
the original destinations at commit. Earlier batches and directories created
during publication can remain after a rejection.

After the last array in a window the receiver replies with the zero-based
indices of regular files it needs, for example
`{"copy":[0],"compare":[2],"reuse":[3]}`.
Number only regular files in traversal order, starting over at each window.
All lists must be strictly increasing, disjoint and in range. Omitted files are
skips. The quick check skips only when size, whole seconds, and nonzero
nanosecond fractions all match (assuming accurate timestamps; local version
tokens guard against concurrent changes on one endpoint only). Matching
whole-second stamps (`mtimeNs == 0`) require a digest to skip even small files.
If the receiver already knows the destination is write-only, it requests a copy
directly. The sender provides one raw 32-byte BLAKE3 digest per comparison in
order. Closing the stream during comparison cancels the scan. If any digests
were requested the receiver replies again with an empty `compare` list and only
adds `copy` or eligible `reuse` entries for mismatches or unreadable files. An
all-skip window uses `{"copy":[],"compare":[],"reuse":[]}`.

Both endpoints partition the combined final `copy` and `reuse` indices in
traversal order. Start a new
data batch before adding a file that would exceed 8 MiB.
Stream a larger file alone. An empty list still requires one commit.
The peers know the batch size from the requested file sizes. For pure-`copy`
batches from 4 KiB through 8 MiB concatenate the file contents in order. Send a
four-byte big-endian encoded length followed by the block. If compression
reduces its size, send a Zstandard frame. Otherwise send the original block.
A length equal to the expected size means raw bytes. A smaller length means
Zstandard. Reject zero, larger lengths and decoded sizes that do not match
exactly. Limit decoding to the expected size. Pure-`copy` batches below 4 KiB
use raw bytes without a length prefix. A pure-`copy` file over 8 MiB follows
the [large-file rules](#large-file-compression). Batches containing any `reuse`
file exchange a signature frame first and follow the
[adaptive block reuse](#adaptive-block-reuse) rules (streaming for a single
file over 8 MiB, packed for batches up to 8 MiB).

Recheck source versions, then send `"commit"` to authorize publication.
Wait for `"committed"` before sending the next commit. While waiting, the
sender can start writing one more length-prefixed pure-`copy` block. For
a following packed (`<= 8 MiB`) `reuse` batch, the receiver prepares the
next signature while publishing the current batch. The sender can read and
hash one batch ahead while waiting for that signature in either reply order.

- If publication finishes first, send `"committed"` immediately. Send the
  signature or report the next batch's failure when the scan finishes.
- If signatures are ready first, send the signature frame. The sender can
  encode and start writing the next payload before `"committed"` arrives.
  Keep publishing even if the signature write blocks. Finish a started
  frame before sending the receipt or a publication failure.

The receiver can decode or buffer the next block while publishing the previous
one. Neither endpoint may discard the earlier outcome because the next block
failed. The sender still rechecks source versions before each commit. Streaming
`reuse` batches over 8 MiB remain unpipelined. At the last commit the sender
can instead stream the entire following manifest window. Keep reading failures
during writes.

Check skipped versions on both ends at the first commit of a window, before
any replacements. The receiver holds a decoded block in memory until commit.
For each published file, flush the stage's userspace buffers, set its
modification time, and check the pinned parent. Apply the source mode subject to
creation defaults (umask or inherited permissions) before exclusive creation,
retain existing access rules on version-checked replacement as in PUT, and leave
skipped files untouched. Unlike standalone PUT—which calls `sync_all` before
publishing—streaming transfers publish atomically via staged `linkat`/`renameat`
without per-file `fsync` or volume `F_FULLFSYNC`, matching default `rsync`
writeback durability while guaranteeing no partially written file is exposed at
the destination path. Where available on Linux, create new buffered files as
unnamed inodes in the destination directory and link them exclusively. Other
files use private named stages. Recheck each directory and
its links on the sender before the commit that publishes or closes it, and
finish any remaining open-ancestor links and directory times at the last commit,
after the files. Keep existing directory modes and apply ordinary creation
permissions to new directories. Invalidate host caches before each receipt.
The final receipt covers the root file, link or closing directory entry.
The receiver can report `{"failed":{"code":"transfer_failed","message":"…","partial":true}}`.
Created directories and committed children can remain after interruption.
The receiver also removes temporary owner access from new directories on
failure or cancellation. It leaves existing directory permissions unchanged.
A failed write of the next offer does not supersede the current receipt.
A missing or malformed commit receipt leaves the sender uncertain. Never
replay writes.
The receiver knows the local result even if it cannot deliver the final
receipt. An interruption before the root is complete still fails the transfer.
Record one host activity result for the operation.

The CLI comparison commands are hidden. Use `okou remote __fs upload <local> <remote>`
or `okou remote __fs download <remote> <local>` with `--device-id` and
`--reason`. The file daemon requests only `svc:fs`.
The local helper sends one newline-delimited
`{"type":"transfer","protocol":"okou-transfer/1"}` message and requires a matching
`{"ok":true,"protocol":"okou-transfer/1"}` reply before sending HTTP. The reply
can include the existing activity thread labels. Keep the local path in the
helper. A missing feature or failed transfer stops the command without a retry.
Optional `--stats` reports helper elapsed time in milliseconds, regular file
and skip counts, batches, copied file bytes and bytes per second.
`manifestFrames` counts arrays and `manifestWindows` counts groups awaiting
a reply. `comparisonBatches` counts windows requiring an extra digest round
trip. `batches` counts confirmed commits, including windows with no payload.
`bytes` counts the logical file bytes copied. `payloadBytes` counts the file
content sent after compression. `controlBytes` counts all remaining bytes in
both directions after the HTTP upgrade, including lengths, digests and
receipts. These counters exclude tunnel overhead.
Helper time excludes CLI startup and device discovery. Public `remote upload`
and `remote download` continue to use rsync for device transfers.

### `svc:terminal`

The browser opens a Control stream on hosts advertising `node.terminal.v1`.
A signed-in owner or current sharing recipient may connect without approving an agent.
Here the signed `owner` bit identifies a user action, including a recipient.
The signed subject identifies the actual caller. An agent requires
the shell capability, a running Run and a current exec grant. There are no
per-terminal permissions. Sharing gives full access to every local shell.

Each viewer opens one authorized terminal stream on a Control session.
Established terminal and desktop streams have no fixed lifetime.
Revocation and explicit grant deadlines still end them. Reconnect with a fresh grant. Never resend input or repeat an operation
after an uncertain outcome.

Frames use a big-endian u32 length and at most
64 KiB of UTF-8 JSON with a `type` discriminator. Send `list` for `ids`
and optional `titles`. The first `list` subscribes this stream until it closes.
The node pushes the latest full list on creation, removal and OSC title changes.
Another `list` requests a fresh snapshot without adding a subscription.
Send `create` for a new controlling view or `attach` with an `id` to watch.
The host atomically subscribes and sends `snapshot` (id, cols, rows),
base64 `output` frames (data) for the current screen, then `control`
(control boolean) and live output. The current view may `take` control.
Only the controller can send `input` (data string) or `resize` (cols, rows).
All three requests include the attached id. Viewers receive `control` and
`size` changes. Any viewer can `end` an id and receive `ended`. A missing
session or failed create returns `unavailable`. Shell exit or falling behind
the bounded output queue sends `detached`. Attach again to resynchronize.

The resident Rust process owns up to 16 PTYs using its user's interactive
login shell. Sessions survive transport loss, not process restart, unbinding
or full local revocation. There is no SSH configuration, transcript store,
input history replay or chat metadata in the terminal protocol.

#### Read-only Agent directory

At authenticated bootstrap the browser reads
`GET /api/remote-devices/agent-catalog/hosts` for the current member. Cold
starts and compacted cursors use a partial index on unrevoked personal
hosts with `hasLocalAgentSession`. Ably's member-scoped
`computerUseHostsChanged` invalidation advances the same sequence as
Devices via `?since=`. A host is added on its first live session and
removed on its last exit or revocation. Older hosts must upgrade to report
this bit. Discovery never probes the whole device directory.

The Node starts one Core event stream for discovery and all viewers. The API can
observe whether a computer has any live sessions and when that changes.
Session names, folders, tools and per-session status travel inside the
iroh Control connection. Registration ignores legacy tool advertisements.

A visible browser opens a regular `agent` stream for each active personal
computer using the same permissions and reverification as the Agent panel.
It sends only `list`. Home, Devices, the sidebar and composer share the live
rows in memory. Search is local. Hiding the page, leaving the account or
losing the last session on a computer releases the corresponding streams.
The dashboard and sidebar share a viewer selected by `pnl_deviceId` and
`pnl_agentSession`. Selecting the same device and name keeps the current
viewer. The selected name appears in the URL and in explicit chat mentions
(`{type: "agent_session", deviceId, name}`). Folder paths stay on the device
and in the encrypted catalog.

#### Local Agent sessions

A browser can request a signed `agent`
operation on a host advertising `node.terminal.v1`. The host determines
Agent availability inside the encrypted connection.
The same Control session, exec access, and terminal reverification apply.
The transport still opens `terminal`. The host selects the Agent protocol
only from the verified, single-use grant. An ordinary terminal grant
cannot select it by sending a different first frame.

Send `list` to discover installed agents, read the catalog and subscribe to
updates. The host sends `agents` (agents, sessions). A large catalog starts
with consecutive `agentSessions` frames (sessions), followed by exactly one
`agents` frame containing the remaining sessions. Each JSON frame fits the
64 KiB limit. Concatenate sessions in wire order and publish the catalog
only after the final frame. Reject interleaved events, incomplete transfers
and catalogs exceeding 8 MiB including framing.

Core lifecycle events refresh the catalog. A status change sends only
`agentStatus` (name, state) for the matching live session. The Core address
stays on the host. Opening a menu uses the subscribed catalog. Clients never
need to poll. Send `list` to check again after a manual installation.

A final `agents` frame with `canInstall: true` allows a verified Web viewer
to send `install` with an `agent` (`codex`, `claude` or `antigravity`).
Older hosts omit this flag. CLI session access does not grant installation.
Independent streams may install concurrently. Each stream waits for its
`installResult` before sending another request to install. The host runs
the selected installer without a PTY or stdin.
`installResult` contains `success` and the refreshed `agents` list.
Disconnecting drops the running installer process group. The CLI handles
authentication inside the session after the user starts it.

A name identifies the current live session on a computer, including after
a restart or name reuse. The host resolves the name to a local Core address
on each attach. Addresses such as `t1` and `t1b` (the twentieth terminal)
are reserved and remain local to the host.

Send `start` (agent, name, cwd), `attach` (name), or
`resume` (name) to open a viewer. Each authorized stream owns an independent
Core attachment. A `snapshot` gives the fresh viewer id, name, cols, rows and
initial byte count. On the Web the count is zero and Core paints the screen
through live `output` frames. A CLI reader can consume the initial screen
text by byte count and finish without waiting for live output.

Use the current viewer id for `input` and `resize`. The Node discards stale
ids and preserves input order within each stream. Keystrokes from different
viewers can interleave. Core handles terminal resizing across attachments.
Output and sizes use the terminal encoding. Disconnecting or detaching closes
only that viewer's attachment. Only `stop` (name) requests termination.
On `unavailable`, `detached`, or a lost reply, inspect the catalog before
issuing any further mutation. Never replay keystrokes on reconnect. An
`unavailable` frame may carry an optional `reason` (currently
`"alreadyExists"` when `start` collides with an existing live or ended session
name); clients ignore unknown or omitted reasons.

### `svc:exec`

`POST /v1/exec` with `Upgrade: okou-exec/1`, `Connection: Upgrade`,
`Content-Type: application/json`, a `Content-Length` body
`{"argv":[...]}` or `{"script":"..."}` plus optional `cwd` (default: the home
directory), `env` (object), `timeoutMs`, and for a script `maxTransferBytes` and
`previewBytes`.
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
  and these files. EXIT includes `stdoutBytes` and `stderrBytes`, the original
  file sizes. TRUNCATED reports bytes sent and the original path once per
  incomplete stream.
- With `previewBytes`, the node waits for exit and sends at most that many
  stdout and stderr payload bytes combined (capped at 16 KiB and
  `maxTransferBytes`). Small text stays unchanged. Large logs send numbered
  excerpts, including diagnostics and recent lines. Binary data stays on
  the device. Framing and status messages are separate from this budget.
- Without `previewBytes`, the node streams raw bytes up to `maxTransferBytes`
  per file. This also applies to nodes that ignore the new field. The CLI
  sets both fields by default and requests raw streaming for `--out` or
  explicit `--max-transfer` limits.
- Closing or resetting the stream only stops the relay. The command keeps
  running, as with the legacy remote exec, and the node still records its
  exit. Send SIGNAL to stop it.
- Files are removed after exit unless delivery was incomplete or output
  exceeds the activity log preview. Retained files expire after one hour.

An `argv` command (rsync) is attached to its stream:

- Its stdout and stderr are pipes the node reads only while the stream has
  send credit, and it stops reading the stream while the child stdin pipe is
  full, so backpressure reaches the child pipes.
- Closing or resetting the stream while the leader is running cancels the
  command. The node sends SIGTERM to the process group and escalates to
  SIGKILL after 2 s if the leader is still running.
- Once the node reaps the leader, it stops signaling the group and allows
  200 ms for trailing output from inherited pipes. EOF on both pipes or a
  disconnect ends the drain early. The leader's exit status and `timedOut`
  are final even if a descendant keeps writing.
- rsync runs as `rsync --server ...`; the CLI points `rsync -e` at a bridge
  that opens `svc:exec`.

### Activity Log

Desktop records local activity and cannot be shared. Standalone `okou-node run`
is always shareable and supports `--activity-log` to opt into local records. Activity
logging is off by default. On shareable nodes, even before the first share,
the API omits thread IDs and titles and the CLI omits reasons. Enabled logs
at `~/.okou/pipe/activity.jsonl` can still include sensitive paths, commands
and output. Local machine access is not a credential isolation boundary.

- `exec`: `running` with `pid`, `cwd`, the labels, and for a script the output
  files (Desktop shows live output from them), then `succeeded`/`failed` with
  the exit status and the first 64 KiB of stdout and stderr.
  `stdoutTruncated`/`stderrTruncated` mark longer output, whose files a script
  record keeps. An `argv` command whose client disconnects before the node
  reaps the leader is `cancelled`.
- rsync `upload`/`download`: `running`, then `succeeded`/`failed`/`cancelled`
  with `bytesTransferred` instead of output.
- `upload` through `PUT /v1/fs/write` or an incoming file transfer: one
  `succeeded` record on publication.
- `pipe`: one record per host, port and session, `running` at the first
  `tcp` stream to that destination and `succeeded` when the session ends.

## Sandbox nodes

For eligible Runs, the Guest starts `okou-node sandbox <run-id>` before the Agent CLI and keeps
its stdin and process handle. CLI exit or cancellation closes the pipe.
The Guest immediately prepares the Run result and either reports it through
`/complete` or stages it for the Runner. In parallel, the Sandbox node
stops accepting connections, removes local sockets and drains existing work
for up to one second. Already accepted QUIC handshakes can finish during this
window so the node can send `(403, shutdown)` before serving any requests.
This also covers connections on a listener retired during relay credential
renewal. If the host fails while the Run is still active, pending QUIC
handshakes abort immediately. Connected peers see a link failure even
when host teardown also withdraws the publisher. If the Run socket
fails to accept a connection, the node exits with an error after cleanup
without waiting for the Guest to close the control pipe.

The Guest enforces a two-second child exit limit starting at pipe closure.
The network drain can use only the time spent preparing and reporting or
staging the result. As soon as that work ends, the Guest kills any remaining
node and reaps it alongside the final telemetry flush, even if the API has
acknowledged completion. This can interrupt an unfinished handshake. The
Runner needs Guest exit for both completion handoff and sandbox reuse.
The Guest gives only the node a private temporary directory for outbound
stream sockets. After reaping the child, the Guest removes that directory
and any remaining Run socket, including after a crash or forced exit.
A fresh instance and socket are created for every eligible Run, including reuse
of a warm Guest.
Proactive Runs receive no node
capabilities and start no Sandbox node. For an agent-initiated prompt, the API
records the verified source Run's eligibility with the queue entry. A child
without a positive record receives no node capabilities, including when an
old queue entry predates this field.
This ephemeral node never enters the personal device directory.

CLI clients use a local Unix socket to register services or ask the node to
dial an authorized endpoint. The Rust process owns the QUIC sessions.
The Guest provides its ordinary Run token placeholder. The existing MITM
proxy resolves it only for the bound API origin. No interactive login or
long-lived node credential is involved. Only the Run's `OKOU_TOKEN` with `sandbox-node:publish`
can register, refresh or withdraw that endpoint. No Desktop enrollment or device approval is needed.

Neither browser sessions nor
personal API tokens can connect to a registered loopback port, including
`--agent-port`, even for the Run owner.

### Read-only agent context

The built-in producer publishes only `svc:agent:context` over a Unix socket.
A separate publisher can offer a custom `svc:agent` on a loopback port.
Only the built-in target accepts a browser ticket. Web checks the Thread ID
and displayed Run ID on each connection before opening the stream.

Every browser Context grant must include the ticket's epoch in
`target.publicationEpoch` (32 lowercase hex digits). Web requires this field
before dialing. CLI grants may omit it.

On `publication_stale` at hello, Web can refresh discovery once under the
same Run throttle. It requires a fresh grant for the same Thread and Run
with a changed endpoint or epoch. On `publication_unavailable` or a second
rejection, Web waits for the next demand event. It skips the last rejected
publication while the view stays open. Web never retries a generic
`policy_denied` based on its message.

From opening the control stream until Web takes ownership of the session,
the QUIC application closes `(403, shutdown)` and `(0, publication_withdrawn)`
retire the diagnostics publication. Web releases the session and waits for
new demand. It then requires a fresh grant for the same Thread and Run with
a changed endpoint or epoch. A peer abort without an explicit application
close remains reportable, including when the handshake never finishes.

Shutdown during `reauth` also ends the session and its pending control read.
Code 403 with `access_revoked` indicates revocation. A protocol `error` reply
retains its meaning even if its code or message matches a transport close.

After handoff, the publisher can disappear while Web opens the Context
stream or writes the initial request. Only the exact QUIC application closes
`(0, publication_withdrawn)` and `(403, shutdown)` indicate expected teardown
at this stage. These closes also pause updates quietly during snapshot reads.

After the first body chunk, a QUIC read timeout likewise pauses updates
without an error report. In each case Web clears stale live statistics and
waits for the next demand to reconnect. Timeouts before the first chunk
and other unexpected connection losses remain reportable.

The publisher sends newline-delimited JSON snapshots. When available,
`context` carries the runtime name, token usage (`input`), window size
(`window`) and visible UTF-8 byte counts by category (`bytes`). Unknown
token values are null. The browser validates these frames as untrusted
Sandbox data. The publisher sends no messages, tool payloads or session
files and stops with the turn.

- A viewer can send `0x56` alone or immediately after `0x54` to request
  a live `harness` object with `framework` and `version`. Codex, Claude Code,
  Antigravity and Grok report the binary version pinned in the guest image. Pi
  reports its bundled SDK version including the patch identifier. This can
  arrive before token samples. Publishers omit unknown versions. Older
  nodes still forward the leading activity selector, and older publishers
  omit the field. Viewers that omit `0x56` retain their existing frame shape.
  Neither completion diagnostics nor saved activity include this field.
- Sending `0x53` requests live subagent progress. Each diagnostics frame
  replaces the previous snapshot. `subagents`
  includes up to 32 entries with a local index, name, task label, status,
  activity category and elapsed seconds. The progress feed excludes prompts
  and raw tool payloads. Completion diagnostics exclude subagents.
- Sending `0x54` requests the progress feed and independent `panel` frames.
  Each panel replaces the previous panel for this Run. The browser reads
  tasks from the thread activity summary. Live panels contain cumulative
  lists of up to 32 connector targets and 16 computer connection
  IDs. Guest records a computer after the
  device tunnel handshake and keeps its ID after disconnect. The browser
  resolves device names through the viewer's directory. Panel data never
  grants access to a device or connector.
- Codex reports last input tokens and model window from the thread rollout.
  Replacement history resets the text counts after compaction. Subagent names
  are Codex nicknames.
- Pi supplies an SDK estimate and window alongside its active messages.
  Usage can be unknown after compaction. When a viewer sends the progress
  opt-in byte (`0x53`), the publisher also streams up to 32 active or
  finished Pi subagents in the same `subagents` format, reading optional
  `name` and `task` labels (up to 96 characters) from each child's `task`
  record and deriving status/activity from its JSONL stdout stream.
  The feed excludes raw messages, reasoning text and
  tool payloads. Completion diagnostics exclude `subagents`.
- Claude Code adds input, cache reads and cache writes from the latest
  assistant usage. The live transcript lacks a window size, so the panel
  omits the percentage. Subagents come from `local_agent` task frames on the
  stream-json output: the spawn description is the name and the subagent type
  is the task label.
- Antigravity reports ACP `usage_update.used` and `size`. Text counts cover
  only visible events in this Run, excluding any restored session history.
  When a viewer sends the progress opt-in byte (`0x53`), the publisher also
  streams up to 32 active or finished subagents (using each subagent's role as
  the name and type name as the task label). The feed excludes prompts,
  raw messages, reasoning text and tool payloads.
- Grok uses the selected ACP model's `totalContextTokens` and the latest
  parent `response_completed` input, including cache reads and writes.
  Turn totals can include child calls. Only parent `subagent_spawned` and
  matching `subagent_finished` events establish child lifecycles. The spawn
  description is the name and the subagent type is the task label. While
  running, a confirmed child session contributes only its latest tool
  category. Its text, tool payloads and usage stay out of the parent context.

Category percentages measure shares of visible text bytes, independently
of the runtime's token usage. They exclude hidden reasoning and images.

### Thread-addressed Sandbox nodes

A Run with `sandbox-node:publish` and a signed
`nodeAssignment` can register its temporary endpoint via
`POST /api/node-tunnel/v3/register`. Each eligible dispatch binds the Run
token to the selected Runner ID and heartbeat generation. The Thread ID is
the stable node ID. Each Run uses a fresh endpoint key. No device entry or
service inventory is created by this registration.

The request carries only `irohTransport`. Use the same endpoint proof as a
device, replacing the installation ID in the signed message with
`thread:<threadId>:<runId>:<runnerId>:<heartbeatGeneration>` from the signed
Run claims. The API checks those claims against the currently running,
attached Run. `POST /api/node-tunnel/v3/state` accepts the same signed body
and updates only a currently registered endpoint. Use it for address and
relay credential changes. Registration requires an unbound Run. Withdraw an
endpoint by sending its `endpointId` to `POST /api/node-tunnel/v3/unregister`
before registering a replacement. Reassignment clears the binding.

On a state update the sandbox can include `irohTransport.relayStatus`.
Its `connectedIndex` is the zero-based position of a connected home in
that request's `relayUrls`, or null if none of the advertised relays was
connected at sampling time. An omitted status means unknown. The API adds
`run_id` and `relay_state` to the existing `request_lifecycle` record and
resolves `relay_region` from its authorized directory. It never
stores this observation or uses it for routing. A connection can become
ready after the snapshot without another address update.

Registration returns the node and Run IDs, verification keys, subject, relay
credentials and `v3Channel`. Send the registered `endpointId` to
`POST /api/node-tunnel/v3/realtime-token` for Ably presence and subscription
rights on that instance's channel. Presence never grants tunnel access.

`POST /api/node-tunnel/v3/connect?service=sandbox` accepts `threadId` and one
service in `target`. Browser sessions can request only `svc:agent:context`.
A different eligible Run owned by the same user and organization can request
`svc:network` or an agent service. With `computer-use:shell:write`, the calling
Run can also request `svc:fs` or `svc:exec` and connect directly to the target's
loopback ports. The API checks presence
and rechecks the Run assignments before signing. Tickets last at most 60
seconds and bind `aud` to the Thread ID, `runId` to the target Run, `eid` to
its endpoint and `scope` to one service. They grant no device access.
The receiver verifies those claims on admission and renewal. Built-in
Context and custom agent sessions stay bound to their individual publishers.

When both address lists are empty, the API publishes a relay wake and
records `relay_wake_published` with the Run ID. A browser grant can include
`target.relayWakeRequested` to identify that decision for this dial.
Publication alone cannot confirm delivery. On a QUIC timeout, the browser
reports the Run ID, elapsed dial time, relay candidate count and wake
decision (unknown if omitted). The sandbox's home region does not identify
the path taken by the browser.

The Guest's existing child owns one in-memory key and the device host's relay
and address watchers. It never starts a device loopback adapter. Only
registration, changed hints or a relay credential rejection require a
transport write. A failed state write or relay configuration ends the host
generation and triggers withdrawal. Local publication and withdrawal require
no API requests. Both host types require attached Ably presence for a new
session. During a transient disconnect, admitted sessions keep their existing
limits and new connections are rejected until reattachment.

Control operations run as the ordinary Guest workload user for the lifetime
of the target Run. They need no local publisher. Use the same `--thread-id`
and `--reason` options on `okou remote exec`, `upload`, `download` and `pipe`.
File transfers and commands use separate sessions. The CLI stops accepting
new jobs on those sessions at ticket expiry and drains admitted jobs.
A renewal cannot change the operation or the target Run. A client connecting to an older host must
handle a rejected Control ticket without trying another target.

A TCP session with the signed `directLoopback: true` claim can open a stream
to any port at `127.0.0.1` during the Run. The host checks the literal host
before any DNS lookup or connection. A renewal cannot add or remove that
claim. Absent the claim, including on older hosts, access requires a published
port.
Each OPEN carries `target: "svc:network"`, `operation: "tcp"` and a canonical
`address: "127.0.0.1:<port>"`. For a publication-bound grant, the host checks the local registry before
connecting and binds each stream to the publisher that owns its port.
Closing a publishing socket withdraws its targets and cancels their streams.
Other streams and the TCP session survive. Until ticket expiry, a new stream
can reach a newly published port or a replacement publisher on the same Run.

Agent and Context grants include the random publication `epoch` (32 lowercase
hex digits) from presence. Only Agent or Context publication rotates
the epoch. Publishing TCP ports leaves both grants valid. An exact
grant with a stale epoch cannot start or renew a session. Network grants
omit the epoch. Ably re-enters with the latest data after reconnect
and never receives any port inventory.

For publication-bound access, keep `okou remote publish --port 3000 --json`
running in the target Run. In the calling Run, use the target Thread ID in
`okou remote pipe 4000 --thread-id <thread-id> --remote-port 3000 --reason "Preview"`.
The CLI requests `svc:network` once and sends the destination port only
when opening a stream. New TCP connections share the session.
The CLI schedules renewal for both devices and Threads. A TCP open near
expiry shares any in-flight renewal. A different Run or endpoint requires
a new pipe. With `--thread-id`, `--service svc:agent` addresses only a
custom agent port. `--service svc:agent:context` selects the built-in
Unix socket and permits only the optional diagnostics selectors described
in [Read-only agent context](#read-only-agent-context) in the viewer-to-publisher
direction.

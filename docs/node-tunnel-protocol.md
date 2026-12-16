# Node Tunnel Protocol (v2)

Okou Desktop, standalone Okou Node and the Sandbox Guest ship the same Rust
binary. All three use v2 with Rust `yamux`. Browser clients use
`@libp2p/yamux`. Both sides open a named service or a TCP stream
with the same framing. The interop suite runs the client against a compiled
Rust node. See `fixtures/node-tunnel/` for ticket and exec examples.

Desktop and Okou Node advertise `node.tunnel.v2` at registration. The supported
versions start at Desktop 1.9.1, Okou Node 1.7.1, Web 0.1265.1 and CLI 11.10.1.
Before cutover, drain older Runner images and running guests, refresh cached
Web clients and confirm the API rollback target supports v2. Pre-cutover
App builds including 0.1265.1 and 0.1266.0 select v2 by reading the enabled-key
list. App responses carry the fixed selection until the Web floor requires
a v2-only build.

## Computer service sessions

A computer advertising `node.service.v1` can negotiate one service per v2
session. The directory exposes `serviceSessions` to compatible clients. The
client requests `service=control` or `service=network` on ticket and pipe
requests. A grouped ticket carries one service in `scope` and an explicit
`operations` allowlist. The Welcome advertises the negotiated service.
A missing capability or an older client retains the target-specific protocol
below. Refusal of an authorization request never enables a broader fallback.

| Service | Operations | Example stream header |
| --- | --- | --- |
| `svc:control` | `exec`, `fs`, `terminal`, `desktop`, `resources`, internal `meta` | `{"target":"svc:control","operation":"fs"}` |
| `svc:network` | `tcp` | `{"target":"svc:network","operation":"tcp","address":"127.0.0.1:8080"}` |

Both sides use the existing framing and operation payloads. The Node checks
the signed operation before dispatch. The browser and an agent have different
identities and tickets. Browser Control excludes raw exec and TCP. For
Terminal or Desktop, the browser also requests a single-use pairing through
`POST /api/node-tunnel/pair-stream`. The API checks interactive access and
publishes a private key bound to the subject, session ID, operation and
`pairId`. The primary stream supplies that ID. The clipboard side stream
uses the active desktop's key. Shared desktop video travels in encrypted
frames on the same DataChannel or relay as input, without a second RTP peer.
Dedicated legacy screen sessions retain their original video negotiation.

Concurrent consumers of the same device, identity and service share a dial and
ticket renewal. Closing a stream leaves siblings running. The browser drops
the session when the last consumer releases it. CLI processes share a local
daemon per authorization context, device and service. Several TCP listeners
can share Network. Delegated pipes remain bound to their explicit targets.
Sandbox `svc:agent` and published ports have independent authorization.

During rollout, `remote_computer_services` projects Control and Network over
existing owner and member grants. A partial grant cannot enable a complete
service. Authorization changes update the existing rows so older readers see
the decision. A scoped approval link keeps `remoteConnectionApproval` and
adds `remoteService=control|network`. Installed iOS versions that ignore the
scope confirm device-wide access for the current recipient. Explicit denials
and longer grants are retained. Device management surfaces expose Control,
with Network available through the CLI and explicit requests.

## Layers

| Layer | Responsibility                                                                  |
| ----- | ------------------------------------------------------------------------------- |
| L1    | Pipe relay WebSocket or direct WebRTC DataChannel                               |
| L2    | Yamux byte streams and per-stream flow control                                  |
| L3    | Handshake, tickets, re-authentication and draining                              |
| L4    | One target per stream, with a JSON request and reply                            |
| L5    | Services: HTTP/1.1 + JSON on a tunnel stream (`svc:meta`, `svc:fs`, `svc:exec`) |

## L1 Links

Web and CLI use the same connection procedure on and off the host. The node
accepts service requests only through authenticated tunnel streams. It does
not bind a local HTTP or WebSocket listener. Desktop waits for a protocol-v2
`ready` message from its bundled node before advertising tunnel capabilities.
The API ignores ports reported by older hosts and returns `localPort: null`
to clients that still require the field. Service targets and forwarding
listeners can still use loopback addresses.

### Relay

- The client asks the API for a tunnel pipe for one Remote Device connection.
  The API creates a relay pairing grant (the existing HMAC grant between API and
  `pipe-worker`) and publishes a private `pipeWake` with `mode: "tunnel"` on the
  node's host channel. Only nodes that advertise the `node.tunnel.v2`
  capability receive `mode: "tunnel"`.
- The node dials `wss://pipe.okou.site/v1/pipes/{pipeId}?mode=tunnel&role=host&...`; the
  client dials the same pipe with `role=client`. The relay pairs them and
  forwards binary messages unchanged.
- Both peers set `mode=tunnel`. The API and Worker authenticate the string
  `v4:tunnel:{pipeId}:{sub}:{role}:{port}:{exp}` using the existing HMAC key.
  Personal legacy hosts and Sandbox publications use port 1. Nodes advertising
  `node.team.v1` require `v5:tunnel` and a signed service mask in the port field.
  The mask is 16 plus a bit for each required service (exec 1, fs 2, forward 4,
  desktop 8, resources 32) and bit 64 for a user session independent of agent grants. It never
  describes an actual TCP destination. The ticket binds
  the same subject and mask in its `relay:<org>:<user>:<mask>` link. A Worker
  without v5 support refuses the grant during rollout.
- The Worker sends a JSON text `{"type":"paired"}` before binary traffic.
  Both endpoints send text `ping` every 10 seconds. The Worker answers `pong`.
  A peer may request a close with `{"type":"close","reason":"..."}`.
  When either paired socket drops, the relay immediately notifies the other
  peer with `{"type":"closed","reason":"..."}` and closes the pipe.
- A link failure ends that link’s session. A fresh wake may retry a missed
  pairing or handshake on a fresh grant. Clients never replay data or retry
  an issued command. A disconnected caller may not know a command's outcome.

### Team access and revocation

A standalone node is private until its owner explicitly selects the organization
or specific current organization members. Each member approves their own agent
per service. Web sessions can control a shared desktop without agent approval.
A managed rsync transfer uses Control on compatible peers. Legacy peers open
a separate exec + fs pipe. All required services must be allowed, and the first
expiry bounds the grant.

Before waking a managed host, the API records the random pipe ID, organization,
owner, caller, connection, service set and expiry, then checks access again.
Interactive sessions have an empty grant set for both owners and sharing
recipients. Revoking an agent permission leaves these pipes open. Removing
the device, share or membership still revokes affected pipes.
Managed nodes must advertise `node.resources.v1` before the API uses the
user-session mask for files and resources. Native desktops and terminals
always use the interactive mask for browser sessions.
A removal, departure, deletion or service revocation selects affected unexpired
pipes. The API sends each Worker object a DELETE to `/v1/pipes/{pipeId}?exp={exp}`
with an `X-Pipe-Revocation` HMAC over `v5:revoke:{pipeId}:{exp}`. The object
persists refusal before acknowledging, including for a grant that has never
connected. It stops forwarding and closes both sockets. A missing acknowledgement
returns `REVOCATION_PENDING` with HTTP 409 for device deletion and HTTP 503 for
sharing or service changes. Retrying the change retries unconfirmed IDs.
An interrupted stream cannot recall data or guarantee a remote process stopped.

### Node rendezvous

A capable host requests `rendezvous: true` at registration. Only an API that
accepts the opt-in persists `node.rendezvous.v1` and echoes the flag. The
host includes this capability in subsequent state reports only after acceptance. The authenticated host exchanges its current generation at
`POST /api/computer-use/hosts/:hostId/rendezvous` for a short-lived WebSocket
URL and a generation-specific event key. Desktop passes both on child stdin.
The Pipe Worker routes by host ID to one `NodeRendezvous` Durable Object.
A replacement socket fences the previous socket and its clients. A lower
generation cannot replace a newer one. Presence requires the active socket
and a recent heartbeat, in addition to API session and permission checks.
A disconnected node ends its sessions and requests fresh credentials.

The Worker checks HMAC-SHA256 over `node-v1:{path}:{exp}:{body}` for each
admission. The path identifies the host, generation and action (host,
presence, event or a single browser pipe ID). The API encrypts the event
name, data and expiry with AES-256-GCM under a separate per-generation key.
Only the API and node have this key. Never log event bodies or signed URLs.
Wakes, access changes, revocation and workspace changes travel on this socket.

For eligible direct sessions the browser requests `rtcSocket=1`. The node
prepares one offer with its ICE candidates and holds the peer open. The DO
retains the offer for up to 20 seconds and consumes it once on browser admission.
The host refreshes after 17 seconds and keeps the previous sockets until
the DO acknowledges the replacement, so an in-flight claim remains valid.
On a cache miss the node gathers a fresh offer for that pipe. The browser
answers and trickles candidates over its scoped socket. Both peers use
negotiated data channel ID 0. The signed ticket, managed deadlines and
three-second setup budget still apply. Delegated sessions stay on Pipe.
For a negotiated Control wake with `directOnly: true`, the host waits for
the prepared connection without dialing Pipe. If direct setup fails before
any operation, the browser requests a new relay-only grant and wake. That
request rechecks access. Both sides dial the new pipe once per pairing attempt.
Older viewers can use Pipe with new hosts. A failed DO operation never
dispatches a second wake through Ably.

### Legacy host WebRTC signaling

Desktop and standalone Node advertise `node.webrtc.v1`. Ordinary sessions on
`node.team.v1` also require `node.webrtc.managed.v1` because older managed
hosts reject the entire wake if it carries a signaling token. The host
derives the same signed member and service binding from the private wake for
both links. Hello, reauthentication and HTTP bearer checks enforce it. The
managed direct link ends at the grant deadline. When both peers support realtime signaling, the API
includes a different short-lived Ably JWT in each half of the authorized
pipe grant.

The browser tries WebRTC once per connection when both peers support it.
The grant still wakes the host and lets it wait for a possible Pipe client.
A browser with an active Ably session can include the optional `rtcSession`
from its realtime token response when requesting a wake. Local offer creation
and ICE gathering start alongside authorization when the user opens a device.
The API returns `rtcChannels` to both peers only for a browser session
with a host advertising `node.webrtc.trickle.v1`. Desktop
advertises this capability only after its node reports support.

Each channel name binds the direction and the unique Pipe for one negotiation.
The host subscribes to `rtc-host:{hostId}:{generation}:{pipeId}` and the
browser to `rtc-client:{orgId}:{userId}:{rtcSession}:{pipeId}`. Both use
their existing Ably connections with a 30-second rewind on initial attach.
The realtime tokens scope reads to the respective host generation or browser
session. Each short-lived Pipe JWT allows REST publication only to the exact
opposite channel for at most 30 seconds. No history polling is needed.

Messages named `rtc` contain `{seq, kind, value}`. Sequence zero carries the
`offer` or `answer` SDP including the DTLS fingerprint. Subsequent messages
carry one `candidate` string for the single data m-line or `end-of-candidates`
with an empty string. Each peer buffers out-of-order messages, ignores
duplicates and accepts sequence numbers 0 through 127. Neither peer waits
for ICE gathering to finish. Desktop forwards frames over stdin by Pipe ID.
Subscriptions end when negotiation finishes or is abandoned.

Without realtime signaling, the API issues a Pipe grant without WebRTC
credentials. CLI sessions use Pipe. Browsers also use Pipe when an older
API returns a token without `rtcChannels`, releasing any prepared peer.

Peers can learn each other's network addresses. ICE uses host candidates and
Cloudflare STUN, with no TURN. A failed or timed-out negotiation leaves Pipe
usable. The browser's three-second direct budget includes ticket authentication.

The ordered, reliable `okou-node-v2` DataChannel carries Yamux chunks up to
16 KiB. The direct setup budget includes ticket authentication. On failure
or timeout the client authenticates over Pipe using the same ticket. Only
the selected session opens streams and renews. A disconnect ends the session.
A new connection selects its own carrier and never replays prior requests.

Delegated clients use only their signed Pipe. Keeping that session open is
required for revocation. Hosts still support older clients that establish
a direct child after pairing.

Revocation prevents new grants and renewals. Worker confirmation covers Pipe
only. An ordinary direct channel can remain open until expiry or local
cancellation. There is no extra Worker polling or lease refresh. Delegated
pipes retain their existing dependency on a paired relay and close the
associated direct link when it closes.

## L2 Yamux

The client opens the first stream for session control and keeps it open.
Up to 128 more client streams carry independent requests or TCP connections.
Yamux owns stream identifiers, flow control, half-close and reset. Socket
message boundaries have no meaning to the decoder.

Each control message and target header is a 4-byte unsigned big-endian length
followed by that many bytes of UTF-8 JSON, at most 65,536 bytes. A reader
preserves bytes after a header for the next message or the service body.

## L3 Session

### Handshake

The client sends `hello` on the control stream and waits for `welcome` before
opening target streams. On failure the node sends `error` and closes the link.

```json
{
  "type": "hello",
  "versions": [2, 2],
  "ticket": "<node ticket>",
  "client": { "kind": "web", "version": "8.943.1" }
}
```

`versions` is the inclusive `[min, max]` protocol range the client speaks;
`client.kind` is `web` or `cli`.

```json
{
  "type": "welcome",
  "version": 2,
  "nodeId": "<host id>",
  "kind": "desktop",
  "nodeVersion": "1.8.0",
  "services": ["svc:meta", "svc:fs", "svc:exec", "tcp"],
  "limits": {
    "maxStreams": 128
  },
  "sessionId": "<uuid>",
  "ticketExp": 1767225600
}
```

`kind` is `desktop`, `gateway` (the v2 wire value for a standalone node) or `sandbox`. `services` lists the targets this session's
ticket allows and the node offers.

```json
{ "type": "error", "code": "ticket_expired", "message": "Ticket expired" }
```

Handshake error codes: `unsupported_version`, `ticket_invalid`,
`ticket_expired`, `wrong_audience`, `protocol_error`.

### Re-authentication

Before `ticketExp`, the client may send
`{"type":"reauth","ticket":"<new ticket>"}`. The new ticket must have the same
`aud` and `sub`. For a temporary grant the signed subject includes the absolute
access deadline, since the session keeps its initial deadline on renewal.
The node answers `{"type":"reauthOk","ticketExp":n}` or an
`error` (the session stays usable until the old ticket expires). After
`ticketExp` the node rejects new target streams with `unauthorized`; open streams
continue.

### Revocation

An `accessRevoked` message with data `"agents"` closes non-owner sessions,
including WebRTC sessions. All other payloads (including legacy null) close
all sessions and clear pending desktop pairings. Old nodes close all sessions
for both messages. The signed owner claim, never the client's kind, controls
this distinction. Re-authentication cannot change it.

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

| Field        | Meaning                                                                   |
| ------------ | ------------------------------------------------------------------------- |
| `iss`        | Always `okou-api`                                                         |
| `aud`        | Host ID or context audience bound to one Sandbox pipe                     |
| `sub`        | `<orgId>:<userId>`, suffixed with `:<access_exp>` for time-limited access |
| `owner`      | Optional true for interactive sessions. Also adds `:owner` to `sub`.      |
| `access_exp` | Optional absolute grant deadline in Unix seconds                          |
| `scope`      | Granted device services or the built-in context stream                    |
| `iat`        | Issued-at, Unix seconds                                                   |
| `exp`        | Expiry, Unix seconds; the API issues 5-minute tickets                     |
| `jti`        | Unique ticket ID                                                          |
| `link`       | Optional binding to a managed or delegated link                           |

- The signing key is derived by the API with HKDF-SHA256 from
  `SECRETS_ENCRYPTION_KEY` and the info string `okou-node-ticket-ed25519-<kid>`.
  Rotating the key means adding a new `kid`; the API publishes every active
  public key.
- Nodes fetch `GET /api/node-tunnel/keys` from their API origin
  (`{"keys":[{"kid":"v1","publicKey":"<base64url raw 32 bytes>"}]}`), cache it,
  and refetch at most once per minute when a ticket names an unknown `kid`.
- A node accepts a ticket only when the signature verifies, `typ` and `alg`
  match, `iss` is `okou-api`, `aud` equals its node ID, `exp` is later than the
  current time, and `link` matches the transport and any managed binding. The node does not check
  `iat`.
- A legacy `link: "loopback"` ticket cannot authorize a session or HTTP request
  over either transport.
- On the generic ticket route, browser sessions may request `svc:meta`,
  `svc:fs` and, on capable nodes, `svc:resources`. The API
  verifies ownership or current sharing and organization membership for
  tickets and relay wakes. Agent grants do not affect that decision.
  The dedicated desktop route applies the same membership checks.
- Agent tokens (the CLI) need the `computer-use:shell:write` capability and a
  device authorized for the run, and may request device scopes.

## L4 Legacy device targets and operation payloads

| Target                | Scope           | Who                                      |
| --------------------- | --------------- | ---------------------------------------- |
| `svc:resources`       | `svc:resources` | web, cli                                 |
| `svc:meta`            | `svc:meta`      | web, cli                                 |
| `svc:fs`              | `svc:fs`        | web, cli                                 |
| `svc:terminal`        | `svc:terminal`  | paired web member or exec-authorized run |
| `svc:screen`          | `svc:screen`    | paired interactive browser session       |
| `svc:exec`            | `svc:exec`      | cli                                      |
| `tcp://<host>:<port>` | `tcp`           | cli (`okou remote pipe`)                 |

The `forward` permission grants `tcp` access to any TCP port reachable from
the device, including local, private network and public destinations. This also
applies to existing grants once the device upgrades. The CLI listens only on
`127.0.0.1`. For example, `okou remote pipe 8080 --remote-host printer.local
--remote-port 80 --connection-id <id> --reason "Preview printer status"`
asks the device to resolve `printer.local` and connect to port 80. The target
uses an IPv4 address, a DNS name or a bracketed IPv6 address and a decimal
port from 1 to 65535. Omitting the host keeps the original `127.0.0.1` target.
Older devices reject other targets when the stream opens. Sandbox publications
remain restricted to their registered targets.

Each target stream begins with a request such as
`{"target":"svc:fs","reason":"Browse files"}`. Optional labels include
`reason`, `threadId` and `threadTitle`. The node answers with
`{"type":"opened"}` or `{"type":"error","code":"refused","message":"..."}`.
After acceptance both sides send raw bytes. A Yamux FIN closes one direction.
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

### Paired screen sharing

`POST /api/node-tunnel/desktop?screen=native` accepts a web session and a single
`connectionId`. The caller must own the device or be a current sharing recipient.
The host must advertise `node.screen.v2` and the tunnel capability.
A shared device requires a managed grant bound to the recipient.
The no-store response identifies the stream with `screen: "native"` and
includes a dedicated `svc:screen` ticket, client relay
grant and a fresh 32-byte base64url pairing key. Only the corresponding private
host wake carries `desktop: {ticketId, pairingKey}`. The key never appears in a
JWS, relay URL or control frame. The node consumes the pairing by ticket
`jti` within 45 seconds and clears pending pairings on revocation. The open
stream ends on revocation, link loss, or ticket expiry (at most 15 minutes).
Reconnect requires a fresh grant. Unsupported nodes have no fallback.

After `opened`, the browser and node exchange ephemeral uncompressed P-256
public keys (65 bytes each, client first). HKDF-SHA256 takes the ECDH secret
as input, the decoded pairing key as salt and the concatenation of ASCII
`okou-screen-v2`, client public key and node public key as info. Split its 64
output bytes into client-to-node and node-to-client AES-256-GCM keys in order.
Each direction starts at sequence zero. A record has a big-endian u16 byte
length followed by ciphertext and a 16-byte tag. Use at most 16 KiB plaintext,
empty AAD and a big-endian 96-bit counter nonce. Reject invalid records and
close on EOF. Each side first sends an authenticated empty record, client
first. The v2 key purpose requires both endpoints to update together.

### Native video

After pairing the node sends ASCII `OKS2`. The browser sends a capability
byte (bit 0 AVC, bit 1 HEVC, bit 2 direct video). At least one video
codec must be offered. Bits 3–4 select the capture ceiling. Zero preserves
the automatic choice, 1 requests 1920 × 1080, 2 requests 2560 × 1440 and 3
requests 3840 × 2160. Fit the source within both bounds without upscaling
or changing the host display. Keep bits 5–7 zero. Changing the ceiling
requires a fresh paired session.

The node replies with
big-endian u16 width and height, u8 codec (1 AVC, 2 HEVC) and u8 local
cursor support. Select only an offered codec. The Mac prefers HEVC over
AVC and Linux requires AVC. Close the session if no common codec is
available.
A direct session can request up to 3840 × 2160 at 120 Hz. Actual cadence
depends on display changes, refresh rate and encoder capacity.

The browser sends a big-endian u32 length and UTF-8 SDP offer, or zero for
in-stream video. Only a direct tunnel with a compatible video receiver
offers a track. The node answers a nonempty offer with a length-prefixed
SDP answer or zero to decline. After a nonempty answer the browser sends
a single byte, 1 for a connected receiver or 0 for in-stream video.
SDP and DTLS fingerprints stay inside the paired channel. The video-only
peer uses host candidates and DTLS-SRTP. It has no separate access grant
and closes with the authorized stream. Capture starts after this choice.
There is no live transport switching or replay of input.

Inside the channel, each downstream packet has a u8 kind, big-endian u32
length and payload. Kind 0 probes unloaded latency, 1 carries a key frame
and 2 carries a delta frame (Annex B access units, 16 MiB maximum).
The track replaces only the video packets. Kind 3 carries
a PNG cursor with two leading u8 hotspot coordinates, or a single zero
for the default cursor. Observers see the cursor in the captured image.

Upstream commands are 0 (acknowledge probe or decoded frame), 1 (u8 local
cursor enabled), 2 (u8 key down, u32 X11 keysym) and 3 (u8 button mask,
u16 x, u16 y), with multibyte fields in network order. The sender limits
outstanding in-stream frames to six and adjusts bitrate using excess delay
above the best observed round trip. Raw frames may be replaced before
encoding and decoded pictures before paint. Never drop encoded references.

The tunnel `welcome` advertises `resolution`, `rtpFeedback` and `clipboard`
in `screenFeatures` for screen sessions. These are baseline capabilities.
The browser uses `pixelScroll` to select the host's wheel input format.

- With an established video track, command 4 reports
  four big-endian u16 values every 500 ms of activity. They carry interval
  packet loss in parts per thousand, RTP jitter in ms, and mean jitter
  buffer and decode times in ms per picture. Use 65535 for unavailable
  values. The host bounds all bitrate changes. In-stream video continues
  to use command 0 for flow control.
- With `pixelScroll`, command 5 carries big-endian u16 x and y in frame
  pixels and signed big-endian i16 horizontal and vertical scroll distances
  in CSS pixels. Positive values scroll right and down. Linux uses the wheel
  button bits of command 3 for discrete scrolling.

Only coalesce adjacent unsent moves with unchanged buttons or adjacent
unsent pixel scrolls. Keep the newest position and sum both scroll axes.
Preserve button and key transitions in order.

The endpoints trust the HTTPS API and authenticated host wake for pairing.
The Pipe relay sees routing metadata, sizes and timing. View-only mode
governs browser input and grants no authorization. Closing the stream
closes the helper pipes. Loss of Mac screen permissions ends active capture.

### Paired clipboard

The host accepts a second `svc:screen` stream on
the same browser tunnel after screen pairing. The browser opens it only
while controlling the desktop. Repeat the pairing proof with the same
secret, fresh ephemeral keys and HKDF label `okou-clipboard-v1`. Keep
the encrypted records and yamux flow control unchanged. At most one
clipboard helper runs per capture. Closing the primary stream or revoking
screen access also terminates that helper and its private staging directory.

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

## L5 HTTP Services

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
can be missing. Per-stream `link` describes WebRTC or Relay. When
available, the worker returns its edge code and the host's egress country
on the host upgrade only. Direct transports omit them.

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

### `svc:terminal`

`POST /api/node-tunnel/terminal` accepts only a connection ID on hosts with
`node.tunnel.v2` and `node.terminal.v1`. A signed-in owner or current
sharing recipient may connect without approving an agent.
Here the signed `owner` bit identifies a user action, including a recipient.
The subject and pipe still identify the actual caller. An agent requires
the shell capability, a running Run and a current exec grant. A browser must pair the terminal stream even on a grouped
session. Delegated grants cannot open a terminal. There are no
per-terminal permissions. Sharing gives full access to every local shell.

The response and private wake use the single-use pairing and encrypted
records described for screen sharing, with HKDF label `okou-terminal-v1`. One stream
represents one viewer. It expires with its ticket (at most 15 minutes).
Reconnect with a fresh pairing. Never resend input or repeat an operation
after an uncertain outcome.

Inside the encrypted stream, frames use a big-endian u32 length and at most
64 KiB of UTF-8 JSON with a `type` discriminator. Send `list` for `ids`,
`create` for a new controlling view or `attach` with an `id` to watch.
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
supports independent `--no-shareable` and `--activity-log` switches. Activity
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
- `upload` through `PUT /v1/fs/write`: one `succeeded` record.
- `pipe`: one record per host, port and session, `running` at the first
  `tcp` stream to that destination and `succeeded` when the session ends.

## Sandbox nodes

For interactive Runs, the Guest starts `okou-node sandbox <run-id>` before the Agent CLI and keeps
its stdin and process handle. CLI exit or cancellation closes the pipe. The
Guest waits for the child and kills it if it fails to exit. A fresh instance
and socket are created for every eligible Run, including reuse of a warm Guest.
Proactive Runs and scheduled or event-driven automations receive no node
capabilities and start no Sandbox node. For an agent-initiated prompt, the API
records the verified source Run's eligibility with the queue entry. A child
without a positive record receives no node capabilities, including when an
old queue entry predates this field.
This ephemeral node never enters the personal device directory.

CLI clients use a local Unix socket to register services or ask the node to
dial an outbound relay. The Rust process owns both sides' Yamux sessions.
The Guest provides its ordinary Run token placeholder. The existing MITM
proxy resolves it only for the bound API origin. No interactive login or
long-lived node credential is involved. Only the Run's `OKOU_TOKEN` with `sandbox-node:publish`
can register, rotate or release that node. No Desktop enrollment or device approval is needed.

Manual publications receive only a host grant. Neither browser sessions nor
personal API tokens can connect to a registered loopback port, including
`--agent-port`, even for the Run owner.

### Agent context and Pi delegation

A turn-scoped publisher owns the agent lease. Independent TCP publishers
can run alongside it. An explicit `--agent-port` competes for the agent slot. The exact offer marker `svc:agent:context` identifies
the built-in producer. It opens no port. Browser sessions can claim only
this marker. `POST /api/node-tunnel/sandbox/context` consumes it once after checking
Run ownership, assignment, generation and lease. Its `svc:agent` ticket uses
a separate audience bound to the Run, publisher and pipe. The relay expires
after five minutes. Reconnection requires another authorized claim.

Each newline-delimited JSON frame carries the runtime name, token usage
(`input`), window size (`window`) and visible UTF-8 byte counts by category
(`bytes`). Unknown token values are null. The browser validates these frames
as untrusted Sandbox data. The relay can observe the counts. By default the publisher
sends no messages, tool payloads or session files. It stops with the turn.

- On a context stream the viewer can send one byte (`0x53`) to request live
  subagent and plan progress. Without it the publisher preserves the
  original frame shape. Each frame replaces the previous snapshot. `subagents`
  includes up to 32 entries with a local index, name, task label, status,
  activity category and elapsed seconds. The relay can see names, task labels
  and plan text. The progress feed excludes prompts, raw tool payloads and plan
  explanations. Completion diagnostics exclude both fields.
- Sending `0x54` requests the progress feed and independent `panel` frames.
  Each panel replaces the previous panel for this Run. It carries tasks and
  cumulative lists of up to 32 connector targets and 16 computer connection
  IDs. These IDs are visible to the relay. Guest records a computer after the
  device tunnel handshake and keeps its ID after disconnect. The browser
  resolves device names through the viewer's directory. Panel data never
  grants access to a device or connector.
- Codex reports last input tokens and model window from the thread rollout.
  Replacement history resets the text counts after compaction. Subagent names
  are Codex nicknames. The optional `plan` follows the active main turn.
  It is absent before the first update. An empty `steps` list clears it.
  Each step has `step` text and a `pending`, `inProgress` or `completed` status.
  The publisher sets `truncated` when clipping after 64 steps or 256 Unicode
  characters per step.
- Pi supplies an SDK estimate and window alongside its active messages.
  Usage can be unknown after compaction. When a viewer sends the progress
  opt-in byte (`0x53`), the publisher also streams up to 32 active or
  finished Pi subagents in the same `subagents` format, reading optional
  `name` and `task` labels (up to 96 characters) from each child's `task`
  record and deriving status/activity from its JSONL stdout stream. The relay
  can see those labels; the feed excludes raw messages, reasoning text and
  tool payloads. Completion diagnostics exclude `subagents`.
- Claude Code adds input, cache reads and cache writes from the latest
  assistant usage. The live transcript lacks a window size, so the panel
  omits the percentage. Subagents come from `local_agent` task frames on the
  stream-json output: the spawn description is the name and the subagent type
  is the task label. When the Run carries the `agentLiveProgress` flag, the
  guest loads TodoWrite, and `plan` carries the main-thread todo text and
  status under the Codex plan limits.
- Antigravity reports ACP `usage_update.used` and `size`. Text counts cover
  only visible events in this Run, excluding any restored session history.
  When a viewer sends the progress opt-in byte (`0x53`), the publisher also
  streams up to 32 active or finished subagents (using each subagent's role as
  the name and type name as the task label) and the main thread's `plan` from
  accepted `update_steps` calls under the Codex plan limits. The relay can see
  those labels and plan text; the feed excludes prompts, raw messages,
  reasoning text and tool payloads. Completion diagnostics exclude both fields.

Category percentages measure shares of visible text bytes, independently
of the runtime's token usage. They exclude hidden reasoning and images.

#### Pi control stream

For Pi Runs admitted with `piDelegation` enabled, send `0x44` (ASCII `D`)
as the first byte instead of `0x53` to opt into
delegation and results. Wait for a typed `subagents` snapshot before sending
commands. Ignore any initial untyped diagnostics. An older publisher may
continue sending diagnostics or close the stream. A client must treat a missing
handshake as unavailable.

The Guest node issues a random `contextKey` in the local registration reply.
After authorizing a stream, it inserts that registration's 36 ASCII UUID
bytes immediately after `D` on the local Unix socket only. The CLI requires
a matching key before accepting commands or returning results. Old nodes
lack a key, so only passive diagnostics and progress work with them. The
browser never sends or receives the key. The relay can observe delegated
messages and final text. Treat Sandbox results as untrusted data.

Both directions use newline-delimited UTF-8 JSON after the initial byte.

```jsonl
{"type":"subagents","subagents":[{"id":0,"name":"Sales","task":"Count orders","status":"running","activity":null,"elapsed":1}]}
{"type":"delegate","requestId":"m1","target":0,"message":"Count only Tuesday orders"}
{"type":"delegate","requestId":"m1","status":"accepted"}
{"type":"subagents","subagents":[{"id":0,"name":"Sales","task":"Count orders","status":"completed","activity":null,"elapsed":4,"result":"55 orders"}]}
```

- Only the second line is a client command. Use `"main"` for the active Pi
  turn or the zero-based numeric ID from the snapshot for a running child.
  A message must contain non-whitespace text. The request ID is a correlation
  string of 1–128 UTF-16 units. Malformed JSON, invalid UTF-8 and lines over
  8192 bytes close the stream.
- `accepted` means Main accepted steering or the child's atomic FIFO write
  succeeded (4096 bytes including JSON framing). Execution may still race
  settlement. Invalid commands, unavailable targets and failed writes return
  `rejected`. There is no hard stop, implicit rerouting or replay protection.
  Losing a receipt leaves delivery unknown.
- A snapshot replaces the previous list. Changes are pushed when observed by
  the Pi watcher. Completed children can include up to 512 Unicode code points
  of final assistant text. Failures use a generic result to exclude provider
  errors. Reasoning, tool blocks and intermediate output stay off this feed.
  A reconnect receives the latest snapshot, so clients can deduplicate
  notifications by Run and child ID. Ordinary diagnostics keep their schema.

### Connect two active Sandboxes

Two active Runs of the same user in the same organization can connect
directly by Run ID through the relay.

1. In Run A, start a TCP service on `127.0.0.1:3000`. Keep
   `okou remote publish --port 3000 --json` running. Its output identifies
   the Run and its published targets. Registration confirms relay readiness
   only. The local listener is contacted when a stream opens.
2. In Run B, run
   `okou remote pipe 4000 --run-id <A> --remote-port 3000 --reason "Preview A"`.
   Connect to `127.0.0.1:4000` in B. Each connection opens a Yamux stream.
3. To reverse the direction, publish in B and use B's Run ID in A.
   Stopping a publisher closes its sessions and leaves other publishers running.

`POST /api/node-tunnel/sandbox/port` atomically checks both Runs and claims
one pending relay for the exact published loopback port. The API issues a
ticket scoped to that canonical TCP target and publisher. The relay expires
within five minutes. Reconnecting requires a new claim. The caller cannot
choose a remote host, access the agent slot through this TCP claim or fall back to a device.

For the agent slot, use
`okou remote pipe 4000 --run-id <A> --service svc:agent --reason "Observe A"`.
The caller needs `chat-event:write`. The context endpoint checks both active
Runs, including the original admission receipt for a delegated caller. It
accepts either the built-in read-only context or an explicitly published
`--agent-port`. The latter uses the Guest's `sandbox:<runId>:<nodeId>`
audience and carries the publisher's protocol. Both tickets authorize only
`svc:agent`. A claim consumes one offer even when a browser and a peer race.
No TCP port, host override or device approval grants agent access.

### Assignment and lifecycle

- `POST /api/node-tunnel/sandbox/offer` derives the Run and owner from the
  agent token and checks that the Run is active and has a Runner. Each TCP port and the agent
  slot have independent leases with one publisher each. Role signatures stay out of storage.
- The publisher rotates idle offers after 40 seconds. Replacement requires
  the previous pipe ID, publisher instance and matching Runner assignment
  and generation. An unreachable publisher loses its lease after 60 seconds.
- `POST /api/node-tunnel/sandbox/release` removes the matching instance.
  Run completion also deletes the registration.

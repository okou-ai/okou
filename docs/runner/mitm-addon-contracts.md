# mitmproxy Addon Runtime Contracts

These contracts cover addon control, logging, WebSocket framing and inspection, and path
normalization. Read the relevant section before changing the addon or its pinned
mitmproxy/wsproto dependencies. See the [testing guide](mitm-addon-testing.md)
for environment setup, commands, and executable coverage.

Credential placement and resolver authority follow the shared
[credential trust boundary](../credential-trust-boundary.md). Sandbox-visible
identity does not grant raw upstream-secret resolution; host-only material
stays outside Guest environment and configuration.

## Dependency compatibility policy

Prefer documented addon hooks and public dependency APIs. Minimize monkey patches
and reliance on private dependency logic: each adaptation must address a concrete
capability unavailable through the public interface. Keep its affected events,
replaced methods/classes, private state access and ordering assumptions as narrow
as possible. A smaller replacement count alone does not establish lower risk.
Prefer an existing state-specific boundary when it covers the required capability.
Choose patch boundaries by their behavioral scope and upstream assumptions.

Keep adaptations in `mitmproxy_compat.py` and `websocket_framing.py`, delegate
protocol state machines to upstream, and use public extension hooks when local
behavior is required. Pass unrelated events through without adapting their command
generators. Avoid copying upstream algorithms or accessing private compression
state. Preserve authentication, accounting, cancellation and resource boundaries
when simplifying an adapter.

Retain exact version gates and real protocol coverage for necessary adaptations.
Re-audit private integration when upgrading dependencies, and remove a bridge when
a supported public API provides the required capability.

Keep the addon's locked runtime dependency closure aligned with the official
release lock, including transitive FFI and codec dependencies. A package satisfying
upstream version bounds is not proof that it matches the standalone. The verified
packaged suite checks the release reference, installed dependencies and readable
frozen-runtime versions; test-only tooling retains its separate constraints.
Interpreter upgrades must also preserve the shared hostname Unicode policy rather
than silently expanding accepted authorities with a newer Unicode database.

The official pinned Linux standalone requires glibc 2.36 or newer on both host
architectures. Establish that host prerequisite before deployment. Runner uses
its own interception CA for sandbox clients. Upstream verification uses the
pinned standalone's bundled certifi roots; the runtime owns public trust updates.
The optional `emudhra` and `emudhra_old` signing modes remain disabled.

## Platform HTTP connection ownership

Firewall-auth resolution and Data Router response registration share the
platform HTTP transport and its bounded HTTP/1 connection reuse. Each caller
supplies its own Run credential and interprets its own endpoint response.
The origin, selected proxy route, proxy credentials, and TLS trust context
define connection identity. Request paths, bodies and application credentials
remain request-local. Only fully consumed persistent responses with valid
framing return to idle. Checkout must reject bytes received
while idle, including bytes buffered during cancellation of the idle reader.
A pending read transfers to the active request and remains owned until consumed
or cancelled. Idle retention is bounded to four connections for at most
60 seconds; the existing request admissions and network
deadlines still govern active work.

A connection reset retires its current pool generation for future dispatch.
Idle sockets close immediately; active requests keep their old generation and
complete response consumption before closing. Old-generation completions and
late failures cannot repopulate or retire a newer pool. Shutdown fences new
dispatch and closes idle sockets without aborting active exchanges. Connection
retirement does not replay requests: OAuth refresh and Data Router registration
keep their existing execution and uncertain-delivery contracts.

## Data Router receipts

The App adds `X-Okou-Data-Usage: v1` to the trusted Data Router authorization
template on new Runs. A supporting proxy advertises `dataRouterReceipts: true`
only for that billable template. The first firewall authorization pins the
protocol for the Run. The App saves an opaque billing reference with its owner
before returning a scoped `Okou-Data-v1` authorization header. The service
credential stays in the proxy. A legacy claim or proxy keeps the bearer flow
and `/api/webhooks/run/data-request` until that Run ends. A legacy proxy
cannot downgrade an already scoped Run.

For scoped requests, strip caller-supplied accounting headers. Forward the
signed `X-Okou-Data-Receipt` verbatim in `{ runId, dataRouterReceipt }` to
`POST /api/webhooks/run/usage-event` with the sandbox credential. Run this once
before releasing the response or error hook. A status read may carry the
original purchase ID even though the HTTP request ID is new. Never parse
vendor results for billing or resubmit a paid call on delivery failure.

The Router also delivers `{ dataRouterReceipt }` directly after final pricing,
including when the Run has ended or MITM missed the response. Both paths use the
[same signed receipt](https://github.com/okou-ai/okou-data-router/blob/main/docs/api/router.md).
The App verifies its signature, destination and original attribution. Pending
has no amount. Explicit zero is final. The first positive final amount and its
usage event commit atomically. The request row survives event compaction.
The local sum limits further authorizations. Normal usage processing handles
wallet deductions, including late arrivals.

Deploy the Router migration and Worker first, then the App migration and API,
then receipt-capable Runner hosts. Preserve the receipt endpoint and the Router
schedule while draining or rolling back hosts. Do not replay historical Run
aggregates as individual charges.

## Cooperative response inspection

Model HTTP JSON inspectors, SSE scanners and all connector response parsers use
bounded owner-loop work steps. A response callback processes at most eight steps
in total across all its decoded feeds; remaining work resumes with an explicit
event-loop yield before each quantum. SSE steps cover at most one blank-line
event boundary or 4 KiB of decoded framing/data, including ignored, malformed
and unterminated lines. Provider-specific JSON limits and usage semantics remain
unchanged.
HTTP model and ordinary X JSON steps feed at most 4 KiB of decoded input to one
response-scoped selective extractor, including escaped text. The existing 65,536-unit document
budget spans all steps and decoder deliveries. Usage becomes authoritative only
after complete-document and compression validation; an abandoned inspection
never finalizes an already valid prefix or reports partial selected fields.
For encodings that require a complete model or X JSON response, the usage
inspector buffers up to 64 KiB of wire data and runs the same steps after
decoding. If the response exceeds that limit, the inspector discards its
buffer. The stream continues forwarding and counting bytes. The normal terminal
response hook starts and joins one inspection owner before final usage reporting
and cleanup.
On connection errors the hook runs buffered model inspection for run observation.
Only fully validated JSON contributes to this observation. Failed requests do
not qualify for successful-response billing or buffered connector inspection.
Network latency is sampled before starting buffered terminal inspection, so
parser work and its scheduling waits do not inflate the network latency field.
Buffered JSON decoding has a 5 MiB output limit.
X NDJSON steps validate at most 4 KiB of row bytes, including slow escaped
scalars, while preserving the total-row work budget, trailing-CR policy and
identity limits. Counts and row reports commit only after a complete accepted
row; EOF finalization does not reparse the buffered row. Blank and invalid lines
also consume steps. Decoder output remains lazy, so a
pending callback retains one wire input, the current decoder output and bounded
parser state, not a queue of later wire callbacks. Zlib and identity output deliveries
are hard chunk-bounded. Brotli keeps its existing documented soft output-batch
limit: an accepted binding batch may exceed a delivery chunk and remain retained
until consumed, but rejected expansion overshoot is released before yielding.
This does not introduce a byte-exact Brotli allocation guarantee. This is not a
lifetime row limit, a billing cutoff, or an alternate price/count fallback.

The exact mitmproxy 12.3.1 compatibility bridge provides two ownership boundaries:
it pauses the HTTP stream before its next body event, and joins the checkpoint's
complete native hook task outside the connection event lock in the reader's
`drain_writers()` boundary before the connection reads again. The native read loop
catches cancellation there and performs its connection teardown before re-raising;
its `DataReceived` dispatch has no equivalent cancellation handler. A task-owned
reader scope defers only that reader's data checkpoints. Hook tasks inherit its
context but retain their own joins, including buffered `HookCompleted`
continuations. Joining includes `HookCompleted` and any buffered events resumed by
it; waiting only for parser completion or inserting a hook alone would allow
reads to accumulate in the runtime's paused queue. The pinned read loop consumes
at most 65,535 wire bytes per read. Unrelated loop work and other connections can
continue while inspection yields. There is no detached addon parser task or
cross-thread reporting owner.

Native full-close commands for the current reader's own connection wait for that
read's registered inspection checkpoints. HTTP/1 can emit end-of-message and a
nonpersistent connection close while its HTTP stream is still paused on an
inspection hook; immediately executing that close would cancel the reader and
abandon a complete response. One reader-owned close intent is executed after the
out-of-lock hook join. Half-closes and closes from other tasks or for other
connections keep native behavior. If external cancellation interrupts the join,
the intent is discarded: native teardown already owns connection closure, and a
second cancellation must not interrupt its `ConnectionClosed` delivery.

Response/error completion joins the same pending owner before finalization and
cleanup. Cancellation or abandonment closes retained iterators and publishes
explicit unparsed state. An interruption on a billable flow logs an underbilling
risk. Other interruptions log a per-run usage warning. An uninspected suffix is
never reported as observed zero. Previously accepted
connector row source events and model usage observations remain intact. Model
abandonment marks parse_error/interrupted coverage and does not finalize a
partially inspected trailing SSE event. Reader cancellation preserves native
`ConnectionClosed` delivery, writer closure and transport removal; resumed terminal
HTTP hooks release parser/stream state and tracked-flow accounting exactly once.
Normal completion and connection errors join pending work before existing decoder
and trailing-event finalization.
Original wire bytes, row ordinals, model usage update semantics and normal
compressed failure/trailing-line semantics are unchanged. Runner and addon ship
together with the pinned runtime; no external wire or database migration is
required.

Executable coverage: `tests/test_x_cooperative_streaming.py` exercises connector
row accounting; `tests/test_x_ndjson_row_fairness.py` covers costly-row slicing,
EOF, exact work acceptance and abandoned partial rows.
`tests/test_model_sse_cooperative_streaming.py` covers model
protocols, partitions, event/fragment bounds and terminal/cancellation handling.
`tests/test_model_json_cooperative_streaming.py` covers decoded-input steps,
escaped/UTF-8 partitions, the exact document budget, terminal validation and
abandonment without partial JSON usage.
`tests/test_model_json_buffered_inspection.py` covers buffered model parser turns,
zstd frame and response buffer limits, interrupted observation, billing separation,
cancellation/recovery and network timing. `tests/test_model_json_buffered_native.py`
covers request-admitted personal subscription usage and pinned terminal-hook completion.
`tests/test_x_json_cooperative_streaming.py` covers ordinary X JSON scheduling,
document budgets, complete-document counts and identities, request-hint fallback
and cancellation recovery.
`tests/test_x_json_buffered_inspection.py` covers bounded terminal JSON steps,
zstd frame and response buffer limits, native terminal-hook completion and cancellation,
and request-admitted usage tracking with explicit encoding constraints.
`tests/test_mitmproxy_response_inspection.py` uses the real runtime read loop,
native HTTP stream hooks and fixture-owned TCP peers for these paths to verify
fairness, byte forwarding and read backpressure. These tests do not claim
production latency or a production load soak.
`tests/test_mitmproxy_response_close.py` additionally drives the native HTTP/1
parser's same-read data/end-of-message/close sequence. It verifies complete X
resource and model JSON/SSE accounting, unchanged body bytes, immediate external
cancellation and native transport cleanup, including responses with no deferred
inspection work.

### Responses WebSocket message inspection

Activated Responses WebSockets use the same owner-loop inspection driver.
Client intent and shared server lifecycle/usage parsing feed at most 4 KiB per
step, with at most eight steps before yielding. Each complete message retains
the existing 65,536-unit total parser-work budget across all feeds. The separate
4 KiB event-type prefix probe and documented non-usage fast path remain bounded
and synchronous. Observations commit only after complete accepted extraction;
failed or abandoned messages never contribute authoritative partial usage.

The native message hook awaits remaining work before forwarding and before the
next message hook. Its pinned `WebsocketLayer.relay_messages` bridge preserves
the original hook, framing and message bytes, protects message history from
earlier deferred trim callbacks, and joins the complete hook continuation in
both peers' existing reader `drain_writers()` boundaries. Each peer waits before
its next read, bounding the paused layer's queued socket input. Successor
messages already in one read transfer checkpoints back to that reader, avoiding a retained chain of
native hook tasks. The addon creates no detached inspection task or payload
queue. Ordinary WebSocket hooks keep their native behavior.

Hook cancellation, reader cancellation, connection errors and terminal release
discard pending parser state and mark interrupted coverage and ambiguous
correlation. A checkpoint abandoned before its hook starts cannot later inspect
the message. An already resumed hook is never completed a second time after a
continuation failure. Earlier complete observations remain valid and later
messages can recover. Deferred trims resume after the native hook, and terminal
cleanup prevents stale completion from restoring usage or retained history.

`tests/test_websocket_cooperative_inspection.py` covers costly accepted/rejected
messages, exact budgets, consistency, recovery, retention and terminal cleanup.
`tests/test_mitmproxy_websocket_inspection.py` uses the real pinned WebSocket
layer and read loop with local TCP peers for forwarding, ordering, read
backpressure, bounded native hook ownership and cancellation. These are local
protocol tests, not live-provider or production latency measurements.

## Platform connector authorization path policy

Registered sandbox requests to the configured platform API normally use the
`api_allow` fast path and never resolve connector credentials. A fail-closed
Runner-owned path policy controls the only product exceptions. Its exact-path
allowlist currently contains `/mcp`; its denylist contains `/api`, `/api/*`, and
`/mcp/*`; every unlisted path is denied connector auth by default. Denylist rules
are evaluated before allowlist rules. These lists are static Runner policy and
cannot be supplied by a sandbox, Agent, or connector.

An allowlisted request still needs a captured, non-malformed private connector
intent before it may continue to normal compiled-firewall owner selection. The
selected firewall must have a valid static base that normalizes to that exact
current resource. Broad or parameterized bases, denied or unlisted paths,
missing or malformed intent, wrong or ambiguous owners, and omitted or removed
connectors retain `api_allow` and receive no connector credential.

Intent and path create only eligibility. A selected current firewall must still
pass permission and network policy, public-destination policy, credential
resolution, and auth revalidation. Its `FirewallAllow` carries an internal proof
to request-header prebinding, optional header streaming, and final request
handling. Platform-origin `connector_auth` binding requires that proof and
re-evaluates the current path policy; the independent `/api/test/*` secret bypass
is unchanged. Once the privileged binding succeeds, the request receives the
same Runner-owned Vercel preview bypass as the ordinary platform `api_allow`
path. The private intent header remains stripped before upstream forwarding.

No API/Runner registry schema changes. Older Runner instances keep the prior
credential-free `api_allow` behavior and therefore may receive the MCP service's
OAuth challenge until replaced. Production-entrypoint coverage is in
`tests/test_request_handler_api_admission.py`.

## Credential preparation and connection lifetime

Async credential resolution and catalog waits do not require the original
upstream socket to stay open. Before applying credentials or continuing to the
provider, HTTP hooks revalidate trusted authority, method/scheme, current run,
firewall owner, permission, route and host policy. A connected destination still
passes ordinary endpoint admission; a live socket alone is not authorization.

Registered custom HTTP API entries may use ordinary Header/Query credentials.
Their asserted domain becomes trusted only after a matching registry-owned custom
candidate and independent DNS-to-original-public-IP agreement. The flow-owned
binding preserves the concrete upstream IP as the acquisition target and leaves
wire Host/`:authority` unchanged. Authority, connection identity, destination and
current custom ownership are revalidated before credential injection and sending.
This exception does not authorize builtin credentials, `auth.base`, or AWS signing
over HTTP; unrelated HTTP traffic retains transparent destination authority.

For an authorized, non-streamed HTTPS request without a live upstream, secure
TLS must remain enabled. The addon selects the validated hostname through the
public `request.host` field and preserves wire Host/`:authority` and body. Normal
mitmproxy acquisition/pooling and upstream certificate-chain/hostname validation
own the next connection and first send. The addon does not replace a Server,
intercept a private before-send event or retry/replay a request. HTTP flow errors,
errored live upstreams and already-streamed/ambiguously-forwarded requests remain
rejected. An unavailable original Server's acquisition error alone is not an HTTP
flow error or permission revocation; eligible preparation leaves that error intact
and delegates the transport outcome to normal acquisition and verified TLS.

The exact mitmproxy 12.3.1 compatibility bridge also prevents a single transient
upstream establishment error from permanently poisoning an open HTTP/2 client
connection. Before delegating a failed `RegisterHttpConnection` to upstream
`HttpLayer.register_connection` (which pops `waiting_for_establishment` and
notifies all concurrent waiters), the bridge evicts that failed `Server` from
`HttpLayer.connections` and tracks it only when a transport actually started and
`ConnectionClosed` has not already arrived, draining any late `ConnectionEvent`s
until `ConnectionClosed` settles so later HTTP/2 retries can open a fresh
upstream connection without `KeyError`, re-entering a terminated child layer, or
unbounded state growth. An eager initial `context.server.error` is reported once
on the first matching stream and does not permanently block subsequent HTTP/2
retries while keeping the original `context.server.error` intact.

TLS identity is separate from public routability. `publicDestination` retains
its concrete endpoint policy and still-valid pending-binding path. A lost binding
or failed pending acquisition without replacement endpoint evidence stays fail
closed; fresh DNS or valid TLS
is not public-IP proof. `auth.base` retains its owned forwarder. Global eager
connections, server-first TCP and existing auth deadlines are unchanged.
Reclassification preserves the pre-injection network-log target, including after
catalog waits, so managed query credentials are not logged. The addon is embedded
in Runner; enforcement requires normal replacement/drain of older instances,
without an API, CLI, registry or database migration.

## TLS connections without a server name

For a valid registered sandbox, a ClientHello without the TLS `server_name`
extension passes through to the original destination on any port. The client
verifies the server certificate. The addon cannot inspect the encrypted HTTP
headers, so it performs no connector matching, credential injection, header
rewriting, HTTP policy checks or per-request logging on this connection.
Clients that need managed credentials must send SNI.

A present but unusable `server_name` extension remains subject to interception.
Invalid sandbox entries and registry lookup failures retain their rejection
path. Intercepted HTTPS requests still require a trusted server name before
any HTTP authority can qualify for credential injection.

## Ordinary connector firewall owner selection

The addon gathers API base matches from the current Run registry. A sole
firewall owner goes directly to permission evaluation. For overlapping owners,
the private `X-Okou-Connector-Intent` header selects an owner when it uniquely
identifies an active match. If intent is unusable, the addon compares complete
request header or query values against placeholders derived from the matched
APIs' credential templates. Basic auth hints render the complete header from
the declared placeholders and any referenced Run variables. A unique result
selects an owner. Requests with no active match or unresolved overlap use
ordinary egress without credential injection. The private intent header is
stripped before upstream forwarding.

Base and permission-rule specificity apply inside the selected owner. Its
permission, account, and destination checks govern the request. Pre-authentication
catalog diagnostics for inactive connectors apply only to a sole active owner.
Continuation after credential replacement revalidates that owner against the
current registry and current destination. See the [owner selection tests](../../crates/runner/mitm-addon/tests/test_firewall_placeholder_selection.py).

Firewall matching governs when managed connector credentials may be attached;
it is not a blanket outbound deny rule. An inline API whose base cannot compile
is omitted from matching. If no compiled API remains, the sandbox stays
registered and requests use the ordinary `allow` path without resolving or
injecting managed connector credentials. This differs from a structurally
invalid registry entry, which is rejected. Independent request restrictions
still apply, and a matched firewall may block a request under its permissions
or network policy before any credentials are attached.

For a shared base with a unique inactive route owner, a request that already
carries that route's authentication material receives HTTP 409
`connector_auth_owner_conflict` before the active base-only owner's credentials
are injected. This guard does not consult intent.

## Gmail send restriction

For registered sandbox requests, trusted authority validation and the existing
browser passthrough run first. The addon then rejects non-browser Gmail send
operations before configurable firewall matching, credential resolution, or
request streaming. Ordinary `allow` grants cannot override this local restriction.
The browser exemption still uses the existing User-Agent heuristic; this is not
a guarantee against clients that imitate a browser.

The restriction covers `messages/send` and `drafts/send` on the normal, upload,
and resumable-upload paths, including upload PUTs, explicit mailbox IDs, and
encoded endpoint spellings. Gmail-host batch paths and the shared Google
`/batch/gmail/v1` path are rejected wholesale. Use individual calls for reads and
draft edits. Unrelated Google API paths retain their existing policy.
Shared-host paths are also checked after bounded decoding and dot-segment
removal, even when no configurable firewall matches. This normalization is only
for classification; it does not rewrite the forwarded request path.

Rejected requests receive a local `403` with reason `gmail_send_blocked` and a
Gmail-compatible `error.message` so SDK callers see the actionable handoff:
create a draft through the existing Gmail draft API, then run the existing
`okou mail link <gmail-draft-id>` command and return the review URL for the user
to review and send. Reuse or update an existing draft when recovering from a
blocked send. The response uses the same instructions in every environment.
No CLI command is added or changed by this restriction.
The session-authenticated API review/send path remains outside this addon guard.

Both request hooks share the restriction. The header hook must not install a
stream or resolve credentials for a rejected flow; the request hook produces the
local response after normal buffering. A local response is not a promise to stop
receiving the client's body immediately. Existing request framing and cleanup
remain in force.

Addon source is embedded in Runner, so old Runner instances must be replaced
or drained for enforcement. The handoff uses an existing CLI command and needs
no CLI rollout. No API, catalog, database, or Runner wire-format migration is
required. `tests/test_gmail_send.py` exercises both request hooks, the browser
exemption, and the existing draft/review handoff instructions.

## Runner-private control and readiness

Runner and its embedded addon ship together. `okou_control_socket_dir` selects
the current managed launch directory; `okou_usage_state_id` is also the control
generation and rotates on restart. Readiness requires a correlated `proxy.status`
reply followed by EOF, then the existing TCP listener probe and one completed
`catalog.warm` request, within the original 20-second startup deadline. A socket
inode alone is not readiness. Only observational startup probes retry, with at
most one second per control attempt; an uncertain warmup is not replayed.

`catalog.warm` takes empty object parameters and prepares raw catalog validation
and the matching diagnostic index on the bounded registry owner, not the control
I/O thread. It returns the credential-free catalog projection used by registry observations:
`available` with file identity and digest, or `unavailable` with file identity
when known and its explicit reason. It does not apply a registry or change
authorization. Missing and invalid sources retain existing fail-closed builtin
behavior and supported local/inline operation. `proxy.status` remains
observational and does not establish catalog warmth.

Runner starts mitmdump with `server=false` because the pinned runtime loads
scripts asynchronously and can otherwise listen before the addon is configured.
The addon's configure hook prepares an existing configured catalog and its
diagnostic index; its managed running hook then starts control and enables the listener. Standalone addon use
without Runner control does not override the server option. This covers
sandboxes reconnecting during proxy replacement before Runner can send its
readiness request. Managed `proxy.status` returns `not_ready` until its own
native server reports a bound listener, so an unrelated process on the selected
port cannot release readiness while asynchronous binding is pending.
Initial mitmdump startup precedes API-provider catalog publication. Supervisor
therefore completes another catalog warmup after provider startup readiness and
before factories, Running status, or discovery. A failed control exchange stops
startup; lifecycle cancellation retains startup rollback ownership. Replacement
mitmdump launches complete their catalog load before process readiness returns.
The loader and diagnostic index reuse the warmed file identity on initial
requests; changed identities still invalidate them. Rule validation shares runtime
syntax parsing without constructing unused matcher objects. Periodic catalog
replacement after admission retains synchronous
validation and diagnostic preparation. Warmup outcome and elapsed time are logged
without policy or credential content; unavailable is not reported as an available
catalog.

The addon owns a separate asyncio I/O thread. It opens the launch directory with
`O_DIRECTORY | O_NOFOLLOW`, requires the effective UID and private permissions,
and exclusively binds `control.sock` with mode `0600`. Runner creates launch
directories with mode `0700`. Neither bind failure nor addon shutdown unlinks an
endpoint: Runner removes the launch directory only after reaping its process
tree. Each side connects/binds through its own live directory descriptor's
`/proc/self/fd/<fd>/control.sock` alias, so long launch paths work on Linux.

Each Unix stream carries one request and at most one terminal reply: a four-byte
big-endian unsigned length followed by UTF-8 JSON. Frames are 1–65,536 bytes;
there are at most 16 admitted connections, a backlog of 16, and a five-second
whole-connection deadline for ordinary requests. Only a fully validated,
current-generation `catalog.warm` with an available registry owner reschedules
connection completion to eleven seconds from dispatch: ten seconds for owner
work plus one second for its correlated reply. Its initial framing still has
the five-second limit. The Rust 20-second readiness/preparation deadline bounds
the entire exchange. An expired catalog waiter returns `deadline` without
cancelling owner work or releasing its admission slot. Partial frames, oversize
lengths, disconnected or slow peers cannot retain admission indefinitely.
Overload closes without reading or inventing a request ID. Malformed or pipelined
peers can observe a reset.

Requests have exactly `requestId`, `generation`, `method`, and `params`. Identifiers
match `[A-Za-z0-9_.-]{1,64}`; duplicate keys, non-JSON constants, and unknown fields
are rejected. `proxy.status` takes empty object parameters:

```json
{
  "requestId": "request-1",
  "generation": "launch-generation",
  "method": "proxy.status",
  "params": {}
}
```

A successful reply contains those identities, `"type": "result"`, and
`"data": {"state": "running"}`. An error instead contains `"type": "error"` and
`"code": "invalid_request"`, `"stale_generation"`, `"unknown_method"`, `"busy"`,
`"not_ready"`, `"deadline"`, or `"internal_error"`;
`requestId` is null when no valid correlation can be recovered. Error generation
always identifies the serving addon. Rust rejects mismatched identities, unknown
response fields/states, extra response bytes, and missing terminal EOF.

`logs.flush` takes exactly `runId` (a canonical UUID) and `path` (an absolute,
normalized path ending in `network-{runId}.jsonl`). Runner freezes the original
run, path, endpoint, and generation before execution; deferred upload never
looks up a current IP registration or follows a replacement addon. The handler
only observes the writer's path key and does not open the supplied path.
Its result echoes `runId` and `path`, the captured `boundary` sequence, `pending`
write count, and `state: processed|deadline`. Up to eight pending prefix tickets
are admitted; exhaustion returns `busy`. Each request observes the prefix every
50 ms for at most four seconds within the connection deadline. Later writes
cannot extend the captured boundary.

Shutdown stops control admission, closes every accepted socket (including tasks
not yet started), and joins the I/O thread before existing blocking drains. The
`logs.flush` method observes a writer-owned, accepted JSONL prefix: it captures
the requested run/path boundary, waits for that prefix to be processed (including
failed append attempts), and returns either `processed` or `deadline`. A
`processed` result is not an fsync or durability acknowledgement. Cancellation
does not release an admitted writer ticket, and a lost reply after transmission
means an unknown outcome; the transport does not automatically replay future
mutations or move business state onto its thread.

Runner and the embedded addon use the private control socket for all flush
coordination. Old Runner instances retain their embedded addon; no
API-first deployment or mixed Runner/addon protocol fallback is needed. This
transport does not implement guest RPC, and unit/packaged runtime
tests do not claim production soak or a measured latency improvement.

### Per-run network observations

`network.snapshot` takes exactly `{"runId":"<run identifier>"}`. It uses the
same frozen launch, bounded read admission and validated registration lifetime
as `usage.snapshot`. It returns `{state: unavailable, runId}` for an unknown
Run or lost launch history. An available response contains `state`, `runId`
and the optional `codex`, `antigravity`, `grokModels` and `grok` recovery
decisions. Each can report `reconnect_required` or `firewall_auth_failed`.
Only `grokModels` can also report `upstream_provider`. A failed catalog
read can hide the provider refresh failure behind a model mismatch.
Prompt failures already retain the provider server error.

Grok observations require the registered Run's bound subscription and
the managed Grok firewall. Keep catalog reads separate from prompt POSTs
because the CLI refreshes the catalog during inference. When upgrading the
pinned CLI, verify that ACP uses `X-Grok-Client-Mode: stdio` and that prompt
requests include `X-Grok-Turn-Idx` while background title requests omit it.
These headers only narrow the observation. Only host resolution can supply
an auth decision. The snapshot contains no account identifiers or credentials.

HTTP completion and interruption update these decisions from the original
target and status before optional logging. Discovery and local auth errors
can occur outside inference. A later matching terminal outcome supersedes
earlier evidence. The executor reads this snapshot only for eligible failures
and preserves the original diagnosis if evidence is unavailable. Neither a
JSONL flush nor a successful write is required for recovery.

Registered TCP flows drain messages into bounded byte counters on the addon
loop. Close and error drain the remaining messages before optional logging,
even when a deferred drain is already scheduled.

The first terminal hook for each HTTP request or TCP flow records directional
sizes and elapsed time using the logging measurement rules. HTTP sizing follows
connector diagnostic replacement and precedes optional logging. If inspection
is cancelled, cleanup counts bytes already received before releasing the streams.
A flow-local marker prevents duplicate terminal callbacks from counting the
transfer again. The four Run counters retain no request details. After the first observation,
the private `usage.snapshot` response includes `traffic` with `netTxBytes`,
`netRxBytes`, positive `connCount` and `maxConnDurationMs`. Each is an integer
between zero and 2^53 - 1. Unknown Runs and lost generations supply no traffic.
Runner reads the counters alongside first dispatch at final telemetry flush,
including for Runs that never reached Agent readiness. Traffic alone does
not advance the inference and diagnostics revision or change token coverage.

### Cumulative per-run inference observations

`usage.snapshot` takes exactly `{"runId":"<run identifier>"}` and returns an
independent MITM source observation. Request and generation identifiers and
terminal EOF use the same strict envelope. Unknown or uninitialized runs return
`{state: unavailable, runId}`; reads never create a run or report missing history
as complete zero. The Rust reader freezes its run and generation before use,
admits at most eight concurrent reads per proxy without a waiting queue, and
releases its socket and permit on cancellation. It rejects invalid quantities,
inconsistent totals/coverage, unknown fields/reasons and mismatched identities.

Runner constructs a source handle with `MitmUsageHandle::from(&proxy)` and freezes
a run with `for_run(run_id)` before calling `snapshot()`.

Available data contains `runId`, `revision`, `sampledAtMs`, `observedResponses`,
`outstandingResponses`, `complete`, `reasons` and `totals`. Totals contain disjoint
`input`, `cacheRead`, `cacheCreation`, `output` and their `total`; exact integers
are bounded by 2^53 - 1. The revision tracks inference and diagnostics state. Sampling time
is wall-clock milliseconds at the coherent read. Explicit provider zero counts
as an observed response. Missing categories contribute no fabricated quantities
and make coverage partial. A registered run before its first inference can have
complete zero totals with zero observed responses.

The optional `firstLlmRequestAtMs` is the Runner host's Unix time in milliseconds
at the first model dispatch. Authorized HTTP inference POSTs and non-prewarm
Responses WebSocket `response.create` client frames share one timestamp per run.
Streaming HTTP records dispatch when forwarding is enabled, before upload EOF.
Discovery, handshake, local rejection before forwarding and server frames cannot
set the timestamp. It is independent of live diagnostics and response completion.
Runner reads it once during final telemetry flush, using the same spawn boundary
as `api_to_spawn`. A missing observation or lost addon generation yields no
latency sample. This field stays on the private control channel.

For runs with live diagnostics enabled, the optional `connectors` list contains
up to 32 distinct registered connector targets in first-use order. Entries are
built-in slugs or `custom:<uuid>` identifiers, each at most 64 ASCII bytes.
An authenticated request admitted for forwarding or an inline provider response
records the target once. Local denials and model traffic add no targets. A new
target advances the revision independently of inference totals. Runner includes
these IDs only in live `run.diagnostics` replies, excluding completion reports.

Validated registry loads initialize lifetimes. Runner records the original addon
`usageGeneration` in each registration and preserves it on same-run refreshes.
Absent or different generation means `history_lost`, including after restart.
Flow attribution is captured before upstream work and survives IP reassignment.
The supported model JSON/SSE and Responses WebSocket parsers feed this state
independently of billing admission. Response identities are scoped to the run
and provider firewall; HTTP without a provider ID uses its flow ID. Repeated
snapshots replace known quantities for one response, and billing flushes do not
clear totals or deduplication. Known partial/error observations remain visible.
Idle WebSockets and proven prewarm do not count as outstanding inference.

The owner retains at most 256 runs, 4096 response identities and outstanding
flow handles per run, and 32768 response identities across the process. Retained
identity strings are bounded at 1024 bytes. Inactive runs remain for five minutes;
registry reconciliation and reads prune them, and registration pressure evicts
inactive runs first. If all run slots are active, a new run remains unavailable.
Response pressure refuses new identities rather than forgetting deduplication;
existing eligible identities remain updatable. Once any run history is discarded,
newly initialized runs conservatively carry `retention_lost` until the next addon
generation, avoiding an unbounded tombstone set. Process exit owns final cleanup.

Coverage reasons are `history_lost`, `retention_lost`, `missing_usage`,
`missing_categories`, `parse_error`, `ambiguous_response`, `unsupported_protocol`,
`interrupted`, `overflow` and `in_flight`. All except `in_flight` are sticky for
the retained run; missing provider evidence can therefore never become an
unqualified complete result. The read copies small totals under a short lock,
without file, parser or delivery I/O. Blocked billing does not block it.

This is an in-memory source measurement, not durable accounting or a combined
CLI query. Runner and its addon ship together; the optional
registry field keeps older entries readable with explicit incomplete coverage.
There is no new listener, guest-selected identity or automatic protocol fallback.

### Delivery admission, observation and shutdown

`delivery.flush`, `delivery.status` and `delivery.drain` take empty parameters.
They concern the whole addon generation, not a caller-selected run or current
IP registration. The same request/generation checks reject stale callers.
No delivery method reads policy files or changes registry/auth ownership.

`delivery.flush` returns `state: admitted|coalesced`, acknowledging only a wake
for the existing billing usage buffer. One delivery worker plus
one queued wake bound admission. Repeated wakes cannot create parallel flush
workers. Actual buffer admission or synchronous fallback may block that worker;
neither the control loop nor its short snapshot lock waits for delivery I/O.

`delivery.status` returns `flows`, `buffered`, `reports`, `workerActive`,
`wakePending`, `closed`, `drainActive`, `flushFailures`, and `outcomes` containing
`success`, `retryable_failure` and `permanent_failure`. Pending counters and
outcome counters share one memory lock. A webhook outcome is recorded before
its original callback and pending-report release. Outcomes count completed
report delivery cycles, including the existing HTTP retries inside each cycle;
they are not source-record counts, billable units or per-request/run totals.
They reset on process restart and omit losses before webhook admission.
`flushFailures` counts internal worker flush failures separately.
These observations cover billing usage, not process diagnostics or run-local
JSONL writes. Process diagnostics make one best-effort nonblocking stderr write
without retention or retries; delivery controls cannot replay dropped events.
See [Logging Boundaries](#logging-boundaries) for the separate logging paths.

One `delivery.drain` observer is admitted at a time; another receives `busy`.
The observer requests the existing worker at most once per second and checks
progress every 50 ms for up to four seconds. It returns
`{state: quiescent|deadline, snapshot: ...}` within the five-second connection
budget. Quiescence requires no active/queued flush and zero flow, buffered and
report counts. It **does not mean every delivery succeeded**: permanent failures
and retry-budget drops can retire work. Known outcome counters remain visible.
This is not a durable journal, complete loss accounting or cumulative token query.

A timeout/disconnect can retire only the observer, never actual worker, buffer
or HTTP ownership. The Runner keeps one background wake request and at most
one queued notification, so job completion does not wait for socket admission.
Each notification freezes its launch target before dispatch. Restart drops the
old local request owner without retargeting old work. Shutdown freezes one
target and spends at most 30 seconds observing drain; only a correlated
`busy` or `deadline` response permits another observation. A lost/invalid reply
stops automatic requests because execution is unknown.

After control stops, `done()` closes delivery admission and joins the actual
flush worker before shutting down the usage executor. It then retries retained
billing usage synchronously under its existing retry/idempotency owner.
Process diagnostics have no shutdown drain. The independent JSONL writer's
shutdown is bounded and best effort; a timeout can leave accepted entries pending.
Runner's existing outer SIGTERM/SIGKILL process stop remains the ultimate bound
for a stuck kernel/network call; no caller deadline safely cancels that call.

The addon delivery SIGUSR1 handler and request/ack files are removed together
with their Rust consumers. Runner's independent service-drain SIGUSR1 is not
this protocol and remains unchanged. API, guest RPC, registry/catalog and log
schemas are unchanged; no mixed embedded-addon transport fallback is retained.

### Registry/catalog application receipts

Runner still publishes complete atomic registry files. Each publication receipt
contains the SHA-256 of the exact serialized bytes, separately from application
evidence. Registration, unregistration and connector synchronization request
acknowledgement after releasing registry and active-run locks. Their success and
retry policies still describe publication: an unconfirmed acknowledgement never
rolls back or automatically republishes configuration.
Initial registration establishes local network-log attribution and runtime-sync
tracking before nonblocking observation admission, including for already-unparked
reused sandboxes. Registration and post-job unregistration both submit receipts
for background observation. Post-job cleanup still publishes the removal and
unregisters the connector runtime before it returns. Each proxy control
generation owns at most one background exchange and one queued publication.
Queue saturation records an unconfirmed outcome without waiting or retrying.
Restart, stop, kill and proxy Drop cancel the old generation's queued/in-flight
local observations, even when registry handles survive. Cancellation leaves
application unconfirmed and preserves the published registry. Frozen targets
never follow a replacement generation. Preparation rollback and connector
synchronization retain their synchronous observation waits.

Moving the receipt wait off startup does not remove addon loading work or certify
first-request latency. Current-file enforcement remains on the request path.

`registry.apply` takes exactly `{"digest":"<64 lowercase hex characters>"}`.
It reads only the configured registry/catalog paths; neither policies nor caller
paths travel in the request. One application can be admitted at a time. The
existing mitmproxy event-loop owner runs validation, compilation and auth-cache
reconciliation synchronously, retaining their ordering with request hooks.
Additional applications receive `busy`. Control waits at most four seconds
within its existing five-second connection deadline. A timeout or disconnect
does not cancel admitted work or release its slot; owner completion does. Owner
shutdown closes admission and cancels queued, not-yet-started work before the
control server stops. No arbitrary worker mutates enforcement caches.
The application owner records internal failures using only their exception type,
even after the control waiter has timed out or stopped. Raw exceptions never
enter the cross-thread application future; an active waiter receives the fixed
`internal_error` response instead of an application receipt.

The result contains `expectedDigest`, `state: applied|superseded|rejected`, and
the actual `snapshot`. `applied` means the bytes actually loaded and compiled
match the requested digest; `superseded` identifies different loaded bytes;
`rejected` means the registry was unavailable. It does not acknowledge bytes
merely because they were requested. If replacement occurs after opening, the
receipt identifies that opened file and the bytes actually read, not the later
path target. Subsequent requests retain their current-file checks.

Available snapshots include the registry digest and opened-file identity
(`device`, `inode`, `mtimeNs`, `size`), plus the catalog dependency. Catalog state
is `not_used`, `available`, or `unavailable`; an available dependency includes
its actual opened-file identity and validated catalog digest (without its
`sha256:` prefix). An unavailable dependency includes its fixed failure reason
and opened identity when known. Independent catalog replacement can change the
compiled view without changing the registry digest. Existing catalog failure
retry/reuse rules remain authoritative.

An applied snapshot can contain unusable entries. `validEntries`,
`rejectedEntries`, and `omittedEntries` are exact counts, with at most 32 rejected
or omitted entry outcomes and explicit `truncated`. Outcomes carry only validated
source IPs (null for invalid keys), fixed reasons, and omitted builtin/custom
counts. Rejections precede omissions in the sample. Responses exclude raw entry
keys, run credentials, policy bodies, routing variables and detailed exception
messages. Registry-level unavailability includes the fixed reason and actual
digest/file identity when available.

`registry.status` takes empty parameters and returns the last completed loader
observation, initially `unobserved`. Ordinary request-time loads update it too.
It performs no file/API I/O or application and never certifies that disk is
unchanged now. A short projection lock is not held during loading/compilation;
status and JSONL flush can progress while application is stalled. These receipts
are process-local observations, not durability receipts or a new policy source.
Runner and addon ship together; shared catalog and API schemas do not change.

## Logging Boundaries

Runner publishes network and proxy log paths only for assignments launched
with Debug Run enabled. Empty paths disable both JSONL outputs for ordinary
Runs. Keep source registration, DNS readiness, non-TCP byte counts, TCP
draining, provider authentication and usage accounting active in both modes.
Only Debug Runs request `logs.flush` and upload network details.

Without a proxy log path, underbilling alerts retain a fixed message, their
classification and selected operational fields such as Run ID and batch counts.
Omit the original message and request context, including destinations, firewall
names, parameters and parser errors, from the independent process event.
Native mitmdump output can include destinations in TLS warnings. The shared
process cannot attribute that text to a Debug Run. Retain the stream, severity
and size without copying unstructured output or malformed envelopes into logs.

The addon and Runner keep traffic records, run-local diagnostics, and process
diagnostics on separate paths:

| Source                         | Sink                                                | Ownership and delivery                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| ------------------------------ | --------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Proxied traffic                | `network-{run_id}.jsonl`                            | Per-run network records. Runner flushes, reads, and uploads this file through the network-log pipeline.                                                                                                                                                                                                                                                                                                                                                                  |
| Addon run diagnostics          | `proxy-{run_id}.jsonl`                              | Per-run structured diagnostics. This file is local and best effort; its row level does not automatically send a record to Axiom.                                                                                                                                                                                                                                                                                                                                         |
| Important addon process events | Exact `VM0_ADDON_EVENT` envelope on mitmdump stderr | Process-global failures and explicit dual-sink alerts. The versioned envelope carries one bounded addon-owned JSON log record: `level`, `message`, and any additional fields supplied by the addon logger. Runner does not maintain an event-family schema; it forwards the complete record so the additional fields remain top-level Axiom fields. Underbilling owns its canonical fields and also retains its structured proxy JSONL row when a run path is available. |
| Mitmproxy-native output        | Mitmdump stdout or unmatched stderr                 | Runner-owned process logging. Stdout remains local at info because its text stream does not preserve severity; unmatched stderr keeps the existing warning path. Neither enters proxy JSONL.                                                                                                                                                                                                                                                                             |

Addon code must not use `ctx.log` for active logging: mitmproxy's terminal
handler does not preserve the addon/native ownership boundary at the Runner
pipe. Use `log_proxy_entry` for ordinary attributable diagnostics and
`emit_addon_process_event` only for the explicit process-integrity or alert
events that need the independent Runner path. The emitter owns `level` and
`message`; callers may add other JSON-serializable fields directly without a
nested fields map. Runner-owned Axiom metadata (`_time`, `context`, `service`,
`runner_hostname`, and `runner_version`) remains authoritative. Callers remain
responsible for redaction and bounded values.

Process events use the Linux Runner's stderr pipe only. Each emission reopens
`/proc/self/fd/2` with independent nonblocking flags, checks the opened pipe's
atomic-write limit, attempts one complete record, and closes the descriptor.
The original stderr flags remain unchanged for mitmproxy-native output. A full
pipe drops the entire event; later events can be delivered once the reader
resumes. There is no application queue, retry, overflow log, or shutdown drain.
Each concurrent emission owns at most one transient descriptor and one bounded
record (4096 bytes). Non-pipe stderr and transport setup/write errors also drop
the event. Input validation and serialization errors still propagate. This
best-effort policy does not change billing delivery or run-local JSONL logging.

Model usage parse-error diagnostics retain at most four initial warnings per
SSE response or activated Responses WebSocket flow. The quota is spent before
JSON serialization, so cumulative warnings stay bounded even when the JSONL
writer drains continuously. WebSocket parser-error kinds share one quota;
valid later messages and correlation transitions do not refill it. Inspection,
parse-error accounting, independent correlation diagnostics, message forwarding,
and valid usage recovery continue after exhaustion. Each WebSocket flow owns its
budget, released with its state by the end or connection-error hook.

### HTTP network logs and usage inspection

HTTP network logs contain request metadata and byte counts. The addon never
adds request or response headers, body content, encodings or truncation markers
to these rows. The Runner enforces the same exclusions during upload.
On connection errors, the response size counts only bytes observed by the
pass-through stream. A declared Content-Length can include bytes that never arrived.
Billing and usage parsers inspect content in memory within their own limits.

HTTP protocol errors can quote headers or body chunks. Network and proxy logs
keep only fixed connection reasons and record the message length for other
errors. The uploader replaces unrecognized HTTP error text with `connection error`.
An interrupted model request still counts as failed even when its headers
reported a successful status.

Production zstd decoding uses `compression.zstd` on the pinned standalone's
Python 3.15.1 interpreter, which is also used by tests and static checks.
The decoder validates up to 64 complete frames in one pass, including skippable
frames. It feeds at most 1 KiB at a time to bound unused tails and drains
buffered output with empty input until `needs_input` permits another chunk.
Each call requests at most 64 KiB and at most one byte beyond the remaining
output allowance. That byte detects overflow and is never retained.

### JSONL append recovery

The asynchronous writer accepts caller-framed JSONL bytes and opens the
Runner-owned regular log files for reading and appending. Before a nonempty
batch, it inspects only the final byte and appends a newline if the existing
tail is unterminated. The separator uses the same bounded short-write loop as
the records. Inspection or write failures retire the batch through the existing
warning and accounting path; flush completion still means processed, not
persisted. Healthy files gain no extra separators.

Recovery never truncates or rewrites existing bytes: Rust also appends to the
per-run network file. This isolates subsequent addon records from a failed
prefix, including after a writer restart, but cannot recover another producer's
record already embedded in a malformed line or serialize independently
interleaved short-write sequences. The existing Runner uploader continues to
skip malformed physical lines and upload independently parseable records.

## Allowed upload streaming and deferred body admission

Large and unknown-length ordinary, platform API, browser and policy-only requests
stream after their header-phase authorization. Non-public-destination connector
requests use the same streaming path only after stream-safe credential resolution
and current registry, connector ownership and TLS/destination checks succeed. The shared
request stream counts every forwarded byte. Response and error handlers read
the full byte count before terminal cleanup releases the stream state. For X
writes with body-dependent pricing, the connector inspects up to 64 KiB in
memory. The request hook confirms completion, determines the price category
and releases the bytes. An early response or an upload over the limit keeps
the endpoint price. Usage is reported only for successful responses.
Small declared bodies up to 64 KiB use mitmproxy's buffered request path.

Data Router requests stay buffered and require a valid Content-Length of at most
1 MiB, except when native framing proves the request ends at headers. Oversized
or unsupported unknown-length uploads terminate at headers before body retention,
credential resolution or upstream forwarding. The limit comes from the TS Data Router
contract through generated Python/Rust bindings. It is a per-request raw-byte
cap, without an aggregate reservation or decoded-JSON memory bound.

Only Router assigns execution identity. After receiving an upstream response
with `X-Okou-Data-Request-Id`, the addon awaits one bounded registration attempt
before response-hook completion releases Run drain tracking, including for
failed tool executions. A registration error does not establish that the tool
did not execute. The addon does not retry registration or replay the upstream
request.

Body-dependent auth.base and AWS SigV4 retain their separate bounded admissions.
Both credential and policy-only `publicDestination` requests stay buffered for
request-phase destination revalidation. Large bodies outside the specialized
auth admissions reserve an independent budget: at most 32 MiB per request,
16 admitted requests and 128 MiB aggregate. A valid bounded Content-Length is
required, except when mitmproxy proves the request ends at headers. Chunked,
unknown/conflicting/invalid-length, oversized and saturated requests terminate
at headers before body consumption, credential resolution or upstream forwarding.
Small declared bodies keep their bounded path. The reservation remains held
through buffered request forwarding and response/error processing; request
failure or cancellation also releases it. An asterisk-form policy allow never
uses its API entry's auth.base/SigV4 owner, so it uses this destination budget.

No registry, API or network-log schema changes are required. Old Runners retain
their embedded-addon behavior until replaced. Native dependency coverage in
`test_mitmproxy_allowed_upload_streaming.py` and
`test_public_destination_body_admission.py` verifies forwarding, retained bytes,
byte accounting, content exclusion, admission and terminal release. Cryptographic
TLS verification remains covered by the native auth-wait suites.

## Managed policy streaming

Managed preset requests select public `request.stream` before body accumulation,
after endpoint/header checks and stream-safe credential resolution. The JSON
scanner validates every value while capturing only bounded policy scalars.
Object frames own exact decoded duplicate-key identity, including escaped keys;
normal usage extraction keeps its existing duplicate semantics.
Headers that already establish EOF reject before credential resolution: native
framing skips the stream callback, and managed policy requires a nonempty body.
Known EOF lets the local rejection response complete without waiting for data.

Each upload validates a chunk before forwarding it. It finishes JSON at declared
length and releases its parser, retaining one final byte until true EOF, trailer
checks and current authorization succeed. Failure clears parser/tail immediately
and discards/counts subsequent bytes without generating native empty-data events.
Cancellation uses native EOF, timeout or disconnect; it need not reset mid-upload.
Headers and valid prefixes may already reach the provider, and their effects
cannot be recalled. Successful body bytes and Content-Length remain exact.

Managed requests have no count, body-size or aggregate admission reservation.
Depth 128, work 262,144 units, keys 4,096 raw bytes and numbers 4,300 raw bytes bound
parser state; long tokens and work accounting can differ from buffered validation.
Opaque value strings can exceed 32 MiB. Detector-owned retention does not grow
with opaque prompt bytes. Total memory can scale with active flows and native transport queues. SSE retains
no complete upload or parser in the detector.

The exact-version compatibility owner closes public-stream gaps at native EOF,
H2 queued/unallocated cancellation and early response completion. Pending uploads
belong to connection readers. H1 header waits include `HookCompleted`, and native
upstream capacity gates H1 ingress outside the event lock. H2 client readers do
not wait for managed header completion or upload capacity: the same reader must
process response `WINDOW_UPDATE`, reset and sibling frames. H2 keeps native
receive credit, protocol buffers and TCP backpressure; the detector does not
establish a global bound on those queues or correct native TCP-drain stalls.
A provider reader drains its matching downstream writer independently of the
blocked upload writer. Parsed EOF and empty protocol queues do not release pending
transport ownership before the owning socket drain.

A provider response can begin before upload EOF. Later upload rejection preserves
that native response object; final authorization uses a predicate that cannot
replace it with a local response. The request hook keeps upload transport
ownership through drain or terminal response even when response headers already
exist, and records completed receive accounting independently of response timing.

These seams preserve native framing, verified TLS, connection selection and
terminal hooks. Compare suspected transport regressions against the same native
forwarding path without detection. Dependency upgrades require re-auditing these
owners and regressions.
Runner/addon ship together; older artifacts keep their embedded behavior until
replaced, and normal artifact rollback restores it. No alternate buffered path,
transparent retry, replay or body worker pool is provided.

## Grok Build authentication

The image pins the stable Linux binary and locks its version through
`/etc/grok/requirements.toml`. To upgrade it, compare the installer artifacts for
both architectures with the versioned downloads, update the digests and
`GROK_VERSION` in `build-template.sh` together with `SANDBOX_CLI_VERSIONS.grok`,
then run the image's direct and primary CLI tests. Guest Agent checks the
API's requested version against its build pin before creating a login.

Guest Agent gives each Grok Run a private `GROK_HOME` under its runtime directory.
It atomically writes a placeholder to `auth.json` before launch. The CLI writes
profile data there, so keep the login, settings and model cache together for
one Run. Before idle reuse or direct handoff, remove the private Grok home
even when log readers still need the surrounding Run directory. Terminal cache
preparation removes the complete Run directory. Never bake a login into the
image or exchange an OAuth grant in the Guest.

Set the selected model as both default and allowlist. The CLI may use
its own model for background session titles. The model firewall injects the
admitted account's bearer token only on `https://cli-chat-proxy.grok.com` for
the listed profile, settings, model, billing and inference requests. A 401
invalidates the cached grant. The next request asks the API for a refresh.
The addon forwards the original failure and never replays inference.

When upgrading Grok, verify that ACP still advertises the pinned version,
accepts the cached login and reports the admitted model. Exercise a disabled
edit with automatic approval enabled. The PreToolUse hook must reject the
edit before the file changes. Check the terminal prompt reply on failures
because the CLI can exit successfully after an upstream error.

Test a prompt 403 separately from a background refusal. Grok 1.0.122
reports numeric `data.http_status` on the `session/prompt` error but can
drop a nested error code or mix it with private text in `data.message`.
Verify that a recognized terminal `[WKE=…]` marker yields only a fixed
diagnostic hint. An unexplained 403 must retain the status without implying
a model restriction. Neither case should trigger credential recovery or
copy provider text into Run events.

Interrupt a text stream and confirm that text chunks and retry notices still
carry `_meta.eventId` in the form `<sessionId>-<sequence>`. The sequence must
increase across prompts. A retry notice can arrive before the last chunk of
the failed attempt. Only the replacement text should be saved.

Keep model routes disabled until the matching Runner, primary agent driver
and client readers are deployed. For rollback, stop new admissions and let
existing Runs finish on their original image and account.

## Antigravity authentication

Only the API refreshes the Google grant. The Guest has placeholders and the
Google token endpoint stays blocked, so AGY cannot repair a 401 itself. A 401 on
a background Cloud Code request ends the Run too. On the `listExperiments` poll
that AGY sends every minute, for example, it signs AGY out and the next inference
fails. The addon therefore keeps a repairable 401 away from AGY. For every
provider request with a host-injected credential, a provider HTTP 401 at response
headers can trigger one recovery until inference succeeds again. The addon
invalidates the consumed entry if it is still current and requests a forced
refresh on the next auth fetch. An expiry renewal already in flight satisfies
that request if it returns a different credential.

AGY sends the request again itself. An empty 503 makes it start a new inference
attempt with its own deadline. It does not retry other requests: without
`loadCodeAssist` it has no model, and until `listExperiments` succeeds it ignores
`.agents/hooks.json`, the Guest's tool policy. Those requests get an empty 307 to
their own path instead. AGY's HTTP client resends them within the original
deadline, so AGY sees only the final answer. The addon never retains a request
for replay or interprets an error inside an already-started stream as a retry
signal.

Concurrent rejections of the same entry share that decision and the existing
auth fetch. They cannot invalidate its replacement. Switching a connector
account can change the auth identity of the whole Run. A late rejection from the
previous identity is still hidden and does not consume the new identity's
retry.

Within one Run, API and auth identity, a completed HTTP 200 on `generateContent`
or `streamGenerateContent` with the current cache entry allows another recovery.
Requests on a previous entry keep their original retry decision. A successful
poll, response headers alone or a connection error cannot restore the retry.
Without a successful inference, a rejected replacement passes through even
after the refresh cooldown. The 120-second limit on forced refreshes applies
independently.

For inference, a confirmed reconnect from the auth API reaches AGY as 424
because AGY retries 502.
The network log preserves the provider 401 with `antigravity_oauth_retry` or
the resolver 502 with `antigravity_oauth_reconnect_required` for host diagnosis.
The proxy error log also records the translated `client_status`, and the
subscription usage record keeps the provider 401. An interruption after
translation preserves the original status alongside the connection error.
The addon treats a marked retry as an intermediate event, so a late terminal
hook cannot erase the next attempt's reconnect diagnosis. An ordinary 401 remains
a terminal outcome. Verify these client behaviors with the pinned CLI parity
job on every AGY upgrade.

## Header-phase credential-resolution failures

If credential resolution fails while preparing a request for authenticated
streaming, the addon delivers the local HTTP status and JSON error.
The exact-version compatibility owner completes that response from the native
request-header hook before `100 Continue`, body buffering or upstream forwarding.
It invokes the normal response hooks and serialization, records the original
status and releases the HTTP flow and its parser/inspection state once. No
credential resolution retry or unauthorized upstream request is introduced.

HTTP/1 sends `Connection: close` and a write-side FIN after the final response.
A full close while a fetch caller is still uploading can turn a delivered error
into `EPIPE`. Native HTTP/1 discards later body data for the completed flow and
owns receive-side retirement through framing completion, peer disconnect or the
existing TCP idle timeout. The error response does not wait for upload EOF, and
the detector adds no body queue, grace delay or timer.

HTTP/2 keeps response DATA and END_STREAM under native peer-window credit. A
connection-owned completion set retires only the rejected upload with NO_ERROR
after its response has actually ended; resetting earlier would discard buffered
error bytes. Send the native end marker after queued response DATA drains, so
credit sufficient for exactly the body also completes the response. Peer reset,
disconnect and protocol-error closure release pending completion state and queued
local response bytes.
Sibling streams retain native progress and the connection stays usable.

The existing firewall action, error classification and proxy diagnostic remain
available. Auth failures first resolved in the normal buffered request hook keep
their structured responses.
Successful authenticated streaming retains byte counters and only the
inspection bytes required for billing.

This changes only the addon lifecycle. Runner/API and network-log schemas stay
unchanged, and old Runner instances keep their previous behavior until replaced.
`test_mitmproxy_header_auth_failure_framing.py` covers incomplete Content-Length,
chunked and HTTP/2 uploads, managed model dialects, queued body data, response
credit, sibling progress, reset and disconnect. `test_header_auth_response_tcp.py`
checks actual incomplete and blocked TCP uploads with ordinary and eager task
scheduling. These are synthetic native transport checks, not live-provider or
production-recovery evidence.

## Personal subscription attribution

Inference records and quota webhooks use the same account from the Run's
`subscriptionUsageIdentity`. Match the flow's Run ID and the provider selected
by the firewall, then verify that the proxy injected all required credentials.
The API independently checks quota reports against the account bound to the
active Run.

Match the exact quota request, including its query string, against both the
original and forwarded URL. When a probe requires a profile lookup for a
routing ID, honor `Retry-After` on either step. Keep the Grok profile body
out of usage reports. It cannot establish account ownership. Neither read
contributes inference tokens.

Grok uses the same HTTP subscription reporting as Claude Code, Codex and
Antigravity. Report each authenticated inference flow once, independently
of Run history. Keep usage observed before a stream interruption and leave
unsupported counters absent. Run totals separately combine observations
of the same response ID.

## Model usage provider and long-context tier

A registry sandbox entry carries `modelUsageProvider` (the `usage_pricing`
provider every billable model usage event reports, which may be a pricing
alias of the run's model) and optionally
`modelUsageLongContextMinTotalInputTokens`, the threshold the API captured
from the run's Built-in route. Request handling copies both into flow metadata
when a firewall matches (`MODEL_USAGE_PROVIDER`,
`MODEL_USAGE_LONG_CONTEXT_MIN_TOTAL_INPUT_TOKENS`) and clears both for
passthrough flows. Billing classifies a source as long-context when its total
input (`tokens.input` + `tokens.cache_read` + `tokens.cache_creation`) reaches
the threshold. The API captures this value from the assigned catalog route:

| Registry value   | Classification                          |
| ---------------- | --------------------------------------- |
| Positive integer | Long-context at or above the threshold. |
| `0`              | Single-tier pricing.                    |

Apply [deployment compatibility](../deployment-compatibility.md) to the API/Runner
payload boundary. The `.fast` suffix follows the observed service tier;
`.ultrafast` is retired and remains only in historical usage categories.
Current catalog and pricing behavior belong to their owning code and contracts.

## Managed credential method boundary

Firewall permissions authorize the request's actual HTTP method. Requests with
`X-HTTP-Method-Override` are rejected before managed credentials are resolved or
injected: providers such as Mailchimp can otherwise reinterpret an allowed POST
as a denied DELETE. Header names are case-insensitive; empty and repeated values
are rejected too. Callers must use the actual method and its corresponding
permission. Requests without managed credential injection retain their existing
behavior.

The shared auth plan applies this check to both the request-header streaming
probe and the buffered request hook, including header, query, AWS SigV4, and
auth-base credentials. `test_firewall_method_override.py` covers the Mailchimp
audience deletion bypass through these hooks. Old runners keep their previous
behavior until deployed; permission catalogs that rely on this boundary must
wait for the runner rollout.

## MCP tool permissions

For a protected MCP endpoint the Firewall buffers the JSON-RPC request and
checks its exact URL, method, tool name and applicable argument restrictions
before looking up or injecting credentials. Run startup and connector runtime
sync deliver `networkPolicies[slug].mcpTools[endpoint]`. The list contains
the server's allowed defaults after applying the member's shared permission
overrides. An empty list allows protocol operations such as `tools/list` and
denies every tool call. A missing or malformed entry blocks the protected
endpoint. Servers declared without permissions use ordinary transport rules.

Credential cache hits undergo the same checks. On a miss, the host identifies
the endpoint to the API, which verifies the selected account and scopes.
Only a provider continuation also sends the exact call and saved answer for
one-time consumption. The host strips `X-Okou-Mcp-Confirmation` and skips
credential caching and concurrent request sharing for that continuation.
Deploy the matching API and Runner before publishing protected endpoints.

## Ordinary query-auth work boundary

Ordinary connector authentication with a nonempty resolved query accepts at most
65,536 raw request-target bytes and 8,192 aggregate query work items. These are
inclusive input limits, checked in the shared injector before any resolved
header mutation, complete query-pair parsing/decoding, or query writeback.
The byte check uses `Request.data.path` before URL component extraction. Within
that bound, the pair check counts raw `&`-separated client query segments,
including empty and shadowed segments, plus the number of resolved query keys.
A genuinely empty query contributes zero client segments. Semicolons and
percent-encoded separators remain data under the pinned mitmproxy parser.

The limits use the existing auth.base/SigV4 work scale, retaining ample room for
ordinary connector requests while bounding both target scanning and pair
materialization. Their separately named constants allow independent policies.
Conservative counting limits pre-merge work even when duplicate credentials or
empty segments would make the final query smaller. This is not a new limit on
the post-injection URL length; resolved data retains the existing auth-service
response bound.

Over-budget requests receive a local 414 with
`query_auth_request_target_too_large` or `query_auth_query_too_many_pairs` through
both public hooks. Header-phase failures complete through native local-response
framing without fallback, a second credential lookup, or upstream bytes. Header
probe rollback restores raw target fields and headers without reparsing the URL,
so native non-ASCII query bytes also retain the local error and exact target.
Diagnostics contain limits and fixed failure text, not query values.

Accepted inputs retain mitmproxy's parser/serializer and the existing single-pass
merge: managed keys replace all decoded equivalents at their first occurrence,
unrelated duplicates/blanks survive, absent keys append in resolved-map order,
and path parameters/fragments remain intact. Missing or empty resolved queries
do not invoke this policy; header-only auth and auth.base retain their separate
behavior. These limits do not bound mitmproxy's initial native HTTP-head buffer.
No Runner/API or persisted-state format changes; old/draining Runners retain
their previous policy until replaced.

`test_query_auth_work_limits.py` exercises exact/first-over bounds, multibyte
targets, empty/shadowed segments, cache reuse, accepted semantics and header-only
auth through public hooks, including partitioned native HTTP/1 admission and
terminal cleanup. It observes the real dependency parsing/writeback boundary
without wall-clock assertions or live provider traffic.

## WebSocket Framing Contract

[`websocket_framing.py`](../../crates/runner/mitm-addon/src/websocket_framing.py)
is a version-pinned private replacement for mitmproxy's WebSocket connection
class. It bounds decoded data before a complete message reaches mitmproxy's
WebSocket addon hooks. The [real-layer integration
tests](../../crates/runner/mitm-addon/tests/test_mitmproxy_websocket_framing.py)
are the executable contract for the behavior described here.

### Limits and allocation boundary

The limits apply to decoded logical messages, not to raw network reads:

| Constant                      | Value   | Scope                                                    |
| ----------------------------- | ------- | -------------------------------------------------------- |
| `MAX_DECODED_MESSAGE_BYTES`   | 256 MiB | One logical message in one WebSocket direction           |
| `MAX_MESSAGE_DATA_FRAMES`     | 8,192   | Data frames in one logical message in one direction      |
| `MAX_AGGREGATE_DECODED_BYTES` | 1 GiB   | All active WebSocket directions in one mitmproxy process |

Each bounded connection has a message budget for one direction. Decoded bytes
are charged as payload data is processed, and the process-wide aggregate budget
reserves the same bytes across all active directions. The limit extension is
appended after negotiated inbound extensions, so permessage-deflate output is
bounded before wsproto delivers decoded content to mitmproxy. A message that
exceeds a byte or frame limit emits no message hook or forwarded data and closes
with WebSocket code 1009 (`MESSAGE_TOO_BIG`).

### Frames, reads, and fragmentation

One network read can contain part of a frame, multiple frames, or a partial
message. The data-frame counter increments once when the first payload for each
data frame arrives, including continuation frames, rather than once per read.
Control frames are passed through and do not consume the data-frame budget. The
decoded-byte and data-frame counters reset only after a complete logical message
has been dispatched, or immediately when the connection closes. Partial frame
state is kept in a mutable `frame_buf` so repeated reads do not repeatedly copy
an immutable prefix.

### Bounded permessage-deflate

When permessage-deflate is negotiated, the framing adapter implements the
public wsproto `Extension` hooks and owns its inbound compression state. It
copies only public negotiated takeover and window parameters; outbound encoding
uses a separate `PerMessageDeflate` instance through its public frame hook. The
adapter neither inherits nor reads/writes upstream private compression state.
Terminal cleanup replaces that opaque sender through public construction,
releasing its prior resources while preserving close-frame encoding.

Compressed input uses the shared bounded cursor: fresh chunks and copied EOF
tails stay within 1 KiB, and carried tails are consumed before fresh source
input. All chunks in one callback share a cumulative decoded-output allowance.

It asks zlib for at most one byte beyond the remaining message and
aggregate budgets. Extra output or a non-empty zlib unconsumed tail is treated as
an overflow lower bound, clears the decompressor and message budget, and closes
the flow with code 1009. A zlib decoding error clears the same state and closes
with `INVALID_FRAME_PAYLOAD_DATA` (1007).

Compression state belongs to a logical data message, not to each frame. Only a
text or binary header starts that state. RSV1-set controls and continuations
are rejected with code 1002; other reserved-bit and framing checks remain with
wsproto. Ping and Pong cannot initialize the next data message's compression
marker. Their completion leaves an interrupted message's marker, decompressor
and cumulative budgets intact; only data-message completion or terminal cleanup
can end that state.

RFC 7692 messages omit the final four bytes of an empty stored block on the
wire. The adapter restores that trailer (`00 00 ff ff`) at the end of a
compressed message and runs that output through the same bound before dispatch.
Permitted `BFINAL=1` blocks end a raw zlib stream, including within a fragmented
message. The adapter continues through unused input with a replacement raw
decoder seeded by the retained sliding window. Every stream shares the same
cumulative output allowance. Retained history is limited to the directional
negotiated window (at most 32 KiB), survives controls and uncompressed messages,
and clears with the decoder on negotiated no-context-takeover completion or
terminal cleanup. No-context-takeover still preserves history between streams
within one logical message. Uncompressed messages
after a compressed message, context takeover, and negotiated no-context-takeover
are connection-local states covered by the real-layer tests. Any rejected or
terminally closed compressed flow clears its decompressor and partial framing
state before the flow can release its connection resources.

### Aggregate ownership and terminal cleanup

The aggregate budget is process-global to the mitmproxy event-loop process. A
completed message keeps its decoded-byte reservation through addon hook
dispatch and forwarding: completion clears the per-message counters but defers
aggregate release until the next event-loop turn. This prevents another active
direction from using those bytes while the completed message is still held by
the hook. Rejection and either-direction connection close release the reservation
immediately. Partial frame, budget, and decompressor state are cleared for both
inbound and outbound close paths.

The first limit violation on each connection is stored as content-free
diagnostic state. At terminal flow cleanup,
`mitm_addon.py`'s
[`_release_terminal_flow_state()`](../../crates/runner/mitm-addon/src/mitm_addon.py)
calls `log_limit_violation()` to consume that state and write a
`websocket_framing_limit` warning for each stored direction. Its structured
fields are `reason`,
`direction`, `limit_unit`, `limit_value`, `observed_value`,
`observed_is_lower_bound`, `close_code`, `run_id`, `flow_id`, and
`firewall_name`; payload contents are not logged. The separate
`release_flow_state()` entry point removes any remaining connection-scoped
diagnostic state without emitting a record.

### Installation and version re-audit

`install_websocket_framing()` is idempotent: it returns when the marked bounded
connection class is already installed, and rejects an unexpected unmarked
mitmproxy connection class. `mitm_addon.load()` installs the adaptation through
the [exact-version compatibility gate](../../crates/runner/mitm-addon/src/mitmproxy_compat.py)
before registering addon options. The gate requires mitmproxy `12.3.1` and
wsproto `1.3.2`; the [runner dependency contract](../../crates/runner/src/deps.rs)
and the addon `pyproject.toml`/`uv.lock` keep those pins aligned.

Before either dependency is upgraded, re-audit the private mitmproxy
connection, frame-buffer and generator integration, plus the public wsproto
extension contract and negotiated parameter behavior described above, and
update the compatibility gate, runner artifact metadata, Python dependency
metadata, and this contract together. The
[`test_mitmproxy_websocket_framing.py`](../../crates/runner/mitm-addon/tests/test_mitmproxy_websocket_framing.py)
suite must continue to pass as the executable framing contract.

## WebSocket handshake inspection boundary

Request classification and 101 response confirmation inspect `Headers.fields`
as raw bytes. They do not obtain full strings through `Headers.get_all()` before
checking the handshake budget. The caller owns one 8,192 limit and passes it to
response confirmation:

- Token lookup spends one unit per visited raw field, including unrelated
  fields, and one per inspected matching-value byte. A complete token at a comma
  or actual field end can return immediately; exhausting the budget is not a
  field ending. Later fields and an irrelevant suffix are not inspected.
- Singleton lookup separately allows at most 8,192 raw fields and an inclusive
  8,192 value bytes. It verifies cardinality and length before stripping SP/HTAB,
  so oversized or repeated key/version/accept fields cannot trigger full-value
  conversion or copying.
- Raw names are length-checked before ASCII case normalization. Key validation
  still requires 24 encoded bytes and 16 decoded bytes; version is `13`, and
  response confirmation requires an ASCII key and the matching 28-byte accept.

Over-budget or invalid handshakes fail closed to ordinary HTTP classification
and terminal usage handling. These are local addon inspection limits, separate
from mitmproxy's raw HTTP head buffering and other header consumers. Old runners
retain their previous inspection behavior until they are updated.

`test_http_header_syntax.py` uses guarded raw values and field sequences to prove
early termination and bounded access. `test_mitmproxy_websocket_header_budget.py`
feeds non-UTF-8 values through real HTTP/1 request hooks and guards the dependency
conversion boundary. `test_model_provider_websocket_lifecycle.py` verifies raw
response confirmation and tracked-flow retention/release. These regressions use
structural assertions, with no timing or allocation thresholds.

## Response Content-Type inspection boundary

The shared response classifier inspects at most 8,192 raw header fields and
8,192 leading Content-Type value bytes per call. It checks field count before
enumeration and name length before ASCII case normalization. Missing or repeated
Content-Type fields do not establish SSE, including a parameterized first value
followed by a duplicate.

For a singleton, the media type must end at a semicolon inside the inspected
prefix or at the actual field end within the byte limit. Exhausting the budget
does not establish a field ending. Only this bounded media type is copied,
stripped of SP/HTAB, and compared case-insensitively with exactly
`text/event-stream`. An arbitrarily large parameter suffix after an early
semicolon is neither decoded nor copied by the classifier. Lookalikes such as
`text/event-stream+json` remain non-SSE.

Missing, ambiguous, or over-budget input follows the existing non-SSE inspector
selection and terminal JSON eligibility shared by usage and failure observers.
This does not prove the body is JSON: a true SSE body with an unclassifiable
header may have no parsed usage or failure event. Request and response wire
headers and streamed bytes are preserved. These local limits do not bound
mitmproxy's raw HTTP-head buffering or other header consumers; old runners keep
the previous behavior until updated.

`test_response_content_type_budget.py` covers parsed HTTP/1 ASCII and non-UTF-8
parameter suffixes through the real response-header hook, guards the dependency
conversion boundary, and verifies parsed usage and unchanged traffic. Structural
raw-value guards and exact-boundary cases protect against unbounded suffix
copies, name normalization, and truncated-prefix matches. The shared failure
reporting suite also verifies the same classification for usage and failure
observers without timing or allocation thresholds.

## Content-Encoding decoder inspection boundary

Shared body decoders inspect at most 8,192 raw header fields and 8,192 total
Content-Encoding value bytes per call, including comma-space separators for
repeated fields. Field count is checked before traversal, and raw names are
length-checked before case normalization. All matching values must fit the
budget before any value is decoded, joined, stripped, or lowercased. Oversized
unrelated names and values are skipped without copying or normalization.

Within budget, decoding preserves mitmproxy's UTF-8/surrogateescape conversion,
comma folding, and existing whitespace/case normalization. Missing and empty
encoding remain identity; gzip, deflate, and br keep streaming support, while
zstd keeps its bounded terminal JSON path. Repeated fields and coding lists
retain their unsupported-encoding behavior.

Budget exhaustion is uninspectable, not proof of identity encoding. Capability
checks decline both streaming and terminal JSON fallback. Successful billable
model responses and registered connector response parsers therefore use the
existing empty 502 response and discard upstream body bytes. The fixed
`content encoding header inspection limit exceeded` diagnostic contains no raw
header data. Upstream errors, non-billable flows, and bodyless responses retain
their existing pass-through policy. Accepted and pass-through responses
preserve wire headers and bytes.

Direct terminal JSON decoding returns an error for exhaustion.

Request billing's Content-Encoding acquisition shares the same raw field and
aggregate value budgets. Exhaustion makes the request body uninspectable, so
body-based billing refinement stays conservative. This inspection outcome does
not itself reject the request or modify forwarded headers or body bytes.

These header-acquisition limits do not bound mitmproxy's initial HTTP-head
buffer or other header consumers, or replace separate request-body,
decompression, and JSON-inspection limits. Old runners retain their previous
local behavior until updated; no wire protocol or persisted state changes.

`test_response_content_encoding_budget.py` exercises guarded raw inputs through
the real response hooks and verifies usage delivery, exact limits, and 502/body
discard behavior. The provider failure suite covers the real 429 response hook
with oversized unrelated names and excess fields while verifying HTTP reports
and pass-through traffic. The regressions use structural work assertions, not
wall-clock thresholds.

The [X request-billing regression](../../crates/runner/mitm-addon/tests/x_connector_usage/test_content_encoding.py)
also verifies conservative billing and unchanged forwarded requests at the HTTP
usage reporting boundary.

## Path normalization work boundary

### Authorization on the raw request path

The Runner and connector diagnostics use the original path for base selection,
connector ownership, rule precedence, captures and permissions. Only literal
slashes separate segments. For example, an encoded site URL in
`/sites/{siteUrl}/sitemaps` stays in one parameter, including each `%2F`.
Before granting access, check explicit permission restrictions once more if
decoding RFC 3986 unreserved ASCII changes the path. A denial or approval
requirement wins. This check cannot grant access, change captures, decode
reserved separators or rewrite the forwarding or signing target.

The firewall controls the HTTP request target. An upstream router that decodes
reserved separators before splitting segments can select a different
operation. Connector authors must account for this when granting parameterized
routes alongside restricted literals. An unmatched raw prefix does not select
connector credentials.

Path validation precedes prefix selection on a configured authority. Malformed
escapes, invalid UTF-8, traversal, introduced query or fragment delimiters and
validation limit violations still produce an ownerless invalid-input decision
before credentials or upload admission. Validation never supplies route data.
Method, AWS selectors, connector intent and network policy still apply.

The source-level invalid-input result maps to the existing unsafe-input diagnostic
response. Catalog, registry, auth-wire and persisted shapes remain compatible.
Old or draining Runners retain their old enforcement until replaced or exited;
publishing a new diagnostic package alone does not repair enforcement.

### Validation work limits

Path safety validation accepts at most 65,536 input characters and five percent
decoding passes. Before whole-segment NFKC, each raw or decoded segment must have
at most 30 consecutive non-starters after compatibility decomposition (NFKD).
This is the [UAX #15 stream-safe input boundary](https://www.unicode.org/reports/tr15/#Stream_Safe_Text_Format):
the addon rejects unsupported paths; it does not insert characters or rewrite
the request path. Already ordered sequences above the limit are rejected too.

The guard decomposes one code point at a time and counts nonzero canonical
combining classes across decompositions. This catches characters with class zero
that decompose into marks, as well as multi-mark expansions. It never applies
NFKD to an unbounded segment. With bounded non-starter runs, the subsequent
whole-segment NFKC cannot perform unbounded canonical reordering per character.
The Unicode scan adds linear work; the plain-ASCII fast path is unchanged.

Long starter-separated Unicode paths remain supported within the total limit.
Existing dot/matrix syntax, malformed escapes, UTF-8, compatibility syntax, and
decode-depth checks remain in place. Matching rejects over-budget paths with the
existing `unsafe_path` decision before credentials are resolved. Shared base and
auth-rewrite URL validation uses the same boundary. During runner rollout, old
runners retain the previous pathological-input behavior until drained; no wire
format or persisted data changes.

`test_request_path_normalization_budget.py` exercises both real addon request
phases, observes the standard-library normalization boundary, and checks denial
before auth as well as successful unchanged Unicode paths. Correctness tests use
structural assertions rather than elapsed-time thresholds.

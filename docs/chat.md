# Chat Design

Chat combines a durable event history, immediate optimistic output, and a
transcript that can enhance action links into interactive cards. This guide
connects those layers and defines their shared identity, rendering, and
lifecycle contracts.

## Architecture and Ownership

- **Event history:** persistent server events own durable facts and ordering.
  The frontend rebuilds chat content and thread metadata from that history or
  its snapshot.
- **Immediate presentation:** page-local optimistic events show user actions
  and streamed assistant text before persistence completes. Shared event IDs
  reconcile them with durable events; they do not become another source of truth.
- **Transcript projection:** message content produces render blocks and trusted
  link descriptors. The transcript owns occurrence identity, card registration,
  insertion, removal, folding, and scrolling.
- **Card resources and actions:** registered signals own a scoped resource's
  asynchronous work under the page or thread lifetime. React presents that
  state in a stable frame. Direct action routes retain authentication,
  authorization, confirmation, and completion ownership outside the card.

Read [event sourcing and optimistic events](#event-sourcing-and-optimistic-events)
for persistence and streaming, and [chat cards](#chat-cards) for link enhancement,
resource ownership, and layout. Follow [React](react.md),
[Platform ccstate](app/platform-ccstate.md), and
[cache/lifecycle](react.md#cache-and-resource-lifetimes) for the underlying framework rules.

## Event Sourcing and Optimistic Events

The frontend combines persistent events with optimistic events for chat content
and thread metadata. The same rules apply to other frontend projections that
show a local event before the server round trip finishes.

### Event Roles

Persistent events are durable server facts. They have the server-owned ordering
and are the authoritative input when the frontend rebuilds a projection from an
event log or snapshot.

Optimistic events are page-local projections created before persistence
completes. They make user actions and streamed assistant text visible
immediately, but they are not a second source of truth and do not have server
ordering.

### Normal Reconciliation

For user actions, the frontend creates an event ID, appends an optimistic event
with that ID, and passes the same ID to the server mutation. When the corresponding persistent
event arrives through the normal event stream:

1. The projection prefers the persistent event and filters out the optimistic
   event with the same ID.
2. Reconciliation removes that matching optimistic event from the page-local
   buffer.
3. The match also settles earlier optimistic events in the same buffer that set
   the same field of the same entity. The later local edit is confirmed, so an
   earlier one that never persisted must not override it when the projection
   replays optimistic events after persistent ones.

Persistent events drive in-session reconciliation, including the session-output
completion rule below. They remain authoritative even if they arrive through a
later sync rather than the mutation response.

### Failure Semantics

The frontend must not remove or roll back an optimistic event merely because a
request fails, aborts, times out, returns no persistent lifecycle event, or
otherwise takes an exceptional path. Do not add error-handler cleanup,
`finally` cleanup, fallback timers, or heuristics that guess whether an
optimistic event should be deleted.

For a user prompt whose send fails, the page keeps the local message in
place and retains its original request in memory for manual retry. A failed
prompt no longer implies an active run. Retry reuses the same client event ID
and payload. A matching persistent event settles either a sending or a failed
prompt, even if the HTTP response arrives later. Refreshing the page discards
both kinds of local state and reloads the authoritative history.

### Realtime notification scope

Each subscription declares its scope. Chat activity and Plan updates use
`threadActivityChanged:<threadId>` on `user-org:<userId>:<orgId>`. OAuth chat
readers can subscribe to that exact channel.

Other member updates such as wallet and connector changes use
`user-org:<userId>:<orgId>:member`, which requires a separate capability.
When one operation affects several memberships, notify each affected pair.
Generation jobs return their own channel and a token scoped to that job.

Only personal Get Started progress uses `user:<userId>` across workspaces.
Organization-wide events such as queue changes use `org:<orgId>`.

### Session Output Streaming

The Guest sends assistant text deltas to its Runner over RPC. The Runner
publishes them to the `run-output:<userId>:<orgId>:<runId>` Ably channel
using the API's run-scoped grant. Hidden runs receive no grant. The stream
includes the provider's assistant text and excludes thinking. Pi runtime
admission follows the route policy.
A visible chat panel subscribes while it has a pending or running run; queued
runs do not subscribe. Run changes and page cancellation reset that subscription.
Each tab shares its authenticated Ably connection for session output and
releases the channel attachment when its final local subscriber leaves.

Streaming and final event insertion derive the same chat event UUID from the
run ID and the delta's `runEventId`. The independent public event sequence
still determines ordering.

Each thread keeps at most one live `output.message` preview. Chunk zero creates
or replaces that thread's preview; later chunks append only when their event ID
matches the current preview. A persistent event with the same ID always wins,
including over late packets. Chunk indices have no gap detection or replay
semantics. Refreshing after missing chunk zero waits for the normal durable
output. Deltas are never written to the database, IndexedDB, or an event log.
When a persisted `output.*` or terminal `run.*` (`run.completed`, `run.failed`,
`run.cancelled`) event arrives, the client clears the thread's preview so an
abandoned preview cannot take the place of newer replies. The Runner publishes
deltas through Ably's REST API even when no frontend is subscribed.

### Review Checklist

- The originating event ID is reused by the server mutation or final output
  insertion.
- Persistent and optimistic projections deduplicate by that shared event ID.
- Persistent events are the only normal trigger for removing matching
  optimistic events and the earlier optimistic edits of the same field they
  supersede.
- A new preview's chunk zero or a persisted `output.*` / terminal `run.*` event
  clears any prior session-output preview for that thread.
- Failure, cancellation, timeout, and missing-event paths do not imperatively
  remove optimistic events.
- A page refresh remains the recovery path for rare exceptional inconsistency.

## Chat Cards

Cards enhance transcript links with interactive presentation. The rules below
define their rendering, geometry, signal registration, and lifecycle ownership.
Recognized URL shapes, provider-specific flows, and individual card behavior
belong in their owning code, contracts, and tests, not a duplicated feature
catalog.

### Portable Action Links

Web Chat may enhance a trusted URL into an interactive card, but other surfaces
show the original link. Its direct destination must remain usable outside Web
Chat and enforce authentication, URL claims, and current action state. Do not
make completion depend on a mounted card. An in-chat dialog can improve the
interaction without replacing the direct route.

Only promote a streaming bare URL once a following boundary proves that later
text cannot extend its path or query. A syntactically closed Markdown link or
image can be recognized immediately. Re-evaluate a durable replacement even if
its text is unchanged: a final bare URL needs no following boundary.

Preserve user-facing action URLs exactly, including every query parameter.
Rendering or opening a link must not execute an action whose owner requires
explicit user confirmation.

### Google Drive upload review

When a Web Chat upload exceeds the inline Drive limit, the Run can request
one review for all originals using `okou mcp request-drive-upload`. Pass the
selected Drive MCP connection, the ID of one existing destination folder and
up to 100 completed Okou file IDs. Return the issued action URL unchanged.
Issuing or reading an action never writes to Drive.

The signed-in member reviews the account, folder link, file names and sizes.
The page requests one server transfer at a time and must stay open to advance
the batch. Large files use the member's resumable upload flow with a matching
Google identity. Small files retain any Google MCP confirmation. Each write
rechecks the account and file revision and claims its slot before contacting
Drive. A second tab or an interrupted response cannot replay that slot.
Only a confirmed preparation failure offers a manual retry.

### Run-scoped attachment approval

For user-approved attachment handoffs, render the file identities and scope
inline in the transcript. Rendering the card never fetches the files. Bind
the confirmation to the original persisted assistant event and its exact
request. Only a signed-in user can start a transfer. Check ownership, current
account selection and all requested files before staging private copies.
The Agent receives no provider credentials or general download capability.

One deterministic input ID per card makes repeated requests idempotent.
The queue reserves these inputs for a fresh Run. Only the active Run that
claimed the input can request download URLs for its committed file IDs.
Private objects stay outside the durable file library. Signing stops at Run
completion or 24 hours after staging, whichever comes first. An issued link
can remain valid for up to 60 seconds after completion, subject to the same
24-hour limit. The hourly cleanup job removes completed inputs after a short
grace period and expires abandoned uploads. Filenames and the conversation
remain in history.

### Registration and Ownership

Keep the pipeline explicit:

1. Parse message content into a pure trusted-link descriptor.
2. Derive a stable resource key.
3. Register signals at the write/command boundary.
4. Produce a render block carrying the registered signals.
5. Present the block in React.

Parse without writes or signal allocation. Derive keys from the actual resource
identity; include the distinctions needed for account, permission, or operation
scope. Register signals before React renders and reuse them for the same scoped
resource. Never allocate signal graphs during render or mutate a registry from
a parser/computed read.

The transcript owns registration, occurrence identity, insertion, removal, and
folding. A card owns its resource/action lifetime under the correct page or
thread signal. Keep subscriptions and polling in that owner, including while a
presentation dialog is closed. Do not move action ownership into a details
viewer or let stale thread work update a replacement card.

Follow [ccstate](app/platform-ccstate.md), [effects](react.md), and
[cache/lifecycle](react.md#cache-and-resource-lifetimes) for graph construction, cancellation, and teardown.

### Fixed Height and Stable Layout

At a given available width, a transcript card keeps stable outer geometry across
asynchronous updates. Different card types and responsive breakpoints can have
different dimensions. Synchronous row structure can determine natural height;
reserve space only for content an asynchronous read can introduce. Explicit
user-owned expansion, such as an inline form, is a separate layout action.

#### Keep the Frame Mounted

Choose geometry before the first asynchronous read and keep one outer DOM frame
mounted for the occurrence's lifetime. Loading, ready, refreshing, error,
unavailable, completion, and retry replace its contents, not the frame.

Do not return `null` after reserving a resource slot. Show an inert unavailable or
retry state inside that slot. Equal final heights are insufficient if React
replaces the entire sized element: transient collapse can make WebKit clamp
scroll position and displace the reader.

Read async state into content—icon, copy, status, and actions—rather than
conditionally switching between pending and ready component types. An unsized
wrapper around replaceable sized children can still collapse. `min-height`,
equal-sized skeletons in separate branches, and retained last data do not prove
that the mounted frame is preserved.

The shared `ChatCard` supplies surface styling, not automatic height/lifetime
ownership. Each card owner must satisfy the contract. See
[`connector-account-action-card.tsx`](../turbo/apps/platform/src/views/okou-page/connector-account-action-card.tsx)
for the persistent-frame pattern and
[`attachment-preview.tsx`](../turbo/apps/platform/src/views/okou-page/attachment-preview.tsx)
for reserved artwork/preview geometry.

#### Reserve Only the Required Geometry

- Bound title, summary, status, and action areas before asynchronous data arrives.
  A spinner, account label, terminal status, or new control cannot silently add
  height or remove an action reservation.
- Keep required controls, identity, scope, and confirmation readable and
  reachable. Clipping them is not a valid fixed-height solution.
- Long raw diagnostics and expanded documents belong in accessible details
  surfaces. Do not duplicate short visible copy behind redundant controls or
  move the actual recovery action into a details dialog.
- Reserve media width/aspect ratio and any fixed header before images, metadata,
  or iframes load. Loading and error content occupies the same area; natural
  resource dimensions cannot resize it.
- Allow localized copy and controls to wrap within their allocated geometry.
  Do not reserve hypothetical rows that no async read can introduce.
- Preserve the existing deliberate user-expansion exception without making all
  asynchronous states expandable.

#### No Content-Size Observation or Compensating Scroll

Do not introduce `ResizeObserver`, mutation observers, or timer/frame loops to
watch card/transcript content dimensions and repair scrolling afterward. Do not
compensate for async height changes by restoring the scroll position on every
render. Preserve geometry directly.

The transcript continues to own scrolling for new messages, navigation, folding,
viewport changes, and composer layout. These causes do not relax the card
contract. A reader following the tail stays at the bottom; a reader reviewing
history retains their position without card-specific corrections. See
[ResizeObserver](app/resize-observer.md) and [styles](app/styles.md).

### Verification

Exercise delayed responses, errors/retries, unavailable resources, action
completion, and background refresh at supported widths. Verify the same outer
DOM frame remains mounted, height is unchanged, and content/actions remain
inside the reserved geometry.

Browser checks must observe scroll results, not only final CSS classes or
heights: bottom gap and bottom-arrow state while following the tail, and visible
message position while reading history. Cover cold/warm navigation, long text,
narrow layouts, WebKit, and Chromium.

The existing
[`chat-card-scroll.ts`](../e2e/playwright/regressions/chat-card-scroll.ts)
regression checks persistent-frame geometry and reading position against a
prepared preview with private authenticated storage state:

```sh
cd e2e
pnpm exec tsx playwright/regressions/chat-card-scroll.ts \
  <app-origin> <api-origin> <thread-id> <storage-state.json> <output-dir> \
  recovery 1
```

Choose the appropriate family/count and an overflowing thread. This read-only
loading check does not authorize actions or establish their completed/error
behavior; cover those through page tests and authorized preview acceptance.
Follow [Platform testing](app/app-testing.md).

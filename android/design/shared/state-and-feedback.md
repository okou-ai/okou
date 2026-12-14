# State and feedback

## Data patterns

Choose a pattern for each read or write. A feature can use different patterns
for different operations. Scope requests, results, and timers to the account,
workspace, and actual object or query. Apply results only while that scope
remains current and authorized.

| Pattern                                        | Use                                                                                                                                                                                                                             |
| ---------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Persistent cache, sync, and optimistic changes | Chat list and history, conversation resources, composer workflow candidates, preferences, accounts, subscriptions, credits and quotas. Confirmed content and confirmed empty results survive process restart.                   |
| Ten-minute memory cache and confirmed updates  | Personal Instructions and the [catalog memory cache](#catalog-memory-cache) for workspace artifacts, workflow management, automations, connectors, [connector firewall permission catalogs and grants](../features/connectors.md#firewall-permissions), and [Feature switches](../features/settings.md#feature-switches-in-developer-options) in `_debug` Developer options. Evaluate freshness at reopen per scope. |
| Process-memory cache by event or run           | For [Conversation follow-ups](../features/conversation.md#completion-and-follow-ups), keep the latest usable result per chat in the current authorized account and workspace while its completed input is still eligible. Keep settled [Credit usage](../features/conversation.md#credit-usage) in a bounded account-and-workspace cache keyed by chat and run IDs. Refresh visible ended runs on a usage update for that chat or a realtime resync. Clear affected usage on access loss or scope retirement.           |
| Bundled offline asset in process memory        | Read and validate [Open source licenses](../features/settings.md#open-source-licenses) from the installed app on first entry. Retain a successful read for the current process, independent of workspace and network sync. Apply shared [read-failure presentation](#content-reads) if unavailable. |
| On-demand query                                | Workspace search and Find. Keep usable results for the same query. Report which part is unavailable when one source fails.                                                                                                      |
| One operation with bounded retry               | Preview, link and access reads, access changes, and export preparation. Retry safe steps. Use confirmed server values for address and access scope. Retain known content while mounted [conversation action cards](../features/conversation.md#conversation-action-cards), [Cloud Browser session previews](../features/conversation.md#cloud-browser-session-preview), and [Mail draft review cards](../features/conversation.md#mail-draft-review) refresh on entry, foreground return, or matching realtime changes. |
| Local view state                               | Filters, expanded Projects, scroll and reading position. Restore by account and scope. Read markers are synchronized business data.                                                                                             |

Show usable persisted data as soon as the account and previously confirmed
scope are identified. Its age affects refresh feedback. Cached confirmed
emptiness is usable data. Refresh permissions and content in the background
at the feature's triggers. Confirmed loss of access or deletion clears the
affected content and cache, stops pending retries, and prevents late results
from restoring access. A write rejection on a still-readable resource leaves
its authorized content available. See [workspace entry](../features/workspace.md).

When a persisted server cache cannot be read or written, keep the confirmed
content already in memory usable and let subsequent sync restore the local
copy. Cache storage failures stay silent in the UI.

Media bytes are an application-owned disposable cache, separate from
permission-scoped business snapshots. Keep cached images, thumbnails, video,
audio, and PDFs across restarts and authorization changes; the media libraries
own memory and disk LRU eviction. Canonical resource resolution still selects the
current file revision and terminal unavailable presentation. Media requests
carry no account cookies, authorization or client identity headers. See
[shared image cache](../features/artifacts-and-sharing.md#shared-image-cache),
[video and audio playback](../features/artifacts-and-sharing.md#video-and-audio-playback),
and [PDF viewer](../features/artifacts-and-sharing.md#pdf-viewer).

Show predictable local changes immediately. Keep unconfirmed reversible
projections and [pending sends](../features/composer.md#send-and-queue)
in memory for the current app process. Persist confirmed results.
Appearance, drafts and draft attachments intentionally retain their local
value on failure. Recover confirmed state on process restart and run normal
sync. For stops or skipping a trigger, show the specific
projection defined in the feature chapter while events continue.

## Catalog memory cache

Scope workspace artifact catalog, workflow catalog, detail, automation rules, connector catalog,
account detail, connector firewall permission catalogs and grants, and
`_debug` Feature switches caches independently by
account, workspace, and read range. Time their ten-minute lifetime from successful read or
confirmed write. On each open or tab entry, reuse a valid entry
immediately and refresh, coalescing overlapping requests for that range.
Filter a loaded catalog locally (or by query for workspace artifacts). If the snapshot expires while the page
stays open, retain its current content. On reentry after expiry, use
[first-read feedback](#content-reads), as on a cold or restarted open,
even if the previous visit still showed content. This entry-time expiry
applies to catalog memory. Usable [persisted data](#data-patterns), such as
chat list, history, and conversation resource snapshots, stays eligible to display at any age.
A terminal refresh failure preserves content, location and edits with the
originating pane's Snackbar.

Show previous confirmation and form input during writes. Apply confirmed
scope, account, selection or enablement in place and re-read other
affected scopes. Invalidated access clears the corresponding cache.
The [chat connector picker](../features/connectors.md#connectors-in-chat)
and [chat workflow candidates](../features/composer.md#slash-workflow-suggestions)
have their own scope and entry rules.

## Automatic retries

Keep one active attempt for the same operation and scope. Use the next
attempt only while the operation is valid, the failure is recoverable, and
another attempt is safe.

- The default bounded budget is three attempts total, with 3 seconds before
  each of the two retries. Terminal errors and exhaustion settle the attempt.
  The owning business rule defines any override.
- Ongoing retry waits are 3, 3, 6, 12, 24, and 48 seconds, then 48 seconds
  between attempts. Use this for recoverable chat-list and conversation
  history reads and safe resends. Workspace discovery without an active
  workspace uses the same backoff with its [entry feedback](../features/workspace.md).
  End the scope on success, loss of access, closure of the reading scope,
  or process exit.
- A valid `Retry-After` overrides the wait for the next eligible automatic
  attempt. Keep the same backoff step for the next failure without a server
  delay. The failure still counts toward feedback thresholds and the bounded
  attempt budget. Each retry belongs to its original scope.
- When authorization is invalidated, cancel the affected pending attempts
  and timers. Enter sign-in for an expired session, access recovery for a
  workspace, chat or resource denial, or reauthorization on an affected account.
  A rejection from a signed file transfer affects the requested resource.
  A later grant triggers the feature's ordinary read path.

Standard reads recover through the existing automatic business triggers.
Keep Back and the original navigation on terminal read failure. Ordinary read
failures have no manual retry or refresh controls. Manual retry
controls are limited to eligible [attachment uploads](../features/composer.md#attachments),
[rejected sends in an existing chat](../features/composer.md#send-and-queue),
and [update check/download](../features/app-updates.md#check-and-download-states).
Forms reuse Save whenever the current edit can be submitted. Access and
verification actions continue from their original feature controls.

Allow a bounded manual status check only when a feature defines how to
reconcile an unconfirmed or in-flight write, including a server-queued write.
Keep new submissions of that write unavailable while the original outcome is
unresolved. `Check status` reads the original draft in
[Mail draft review](../features/conversation.md#mail-draft-review) and reads
canonical banking status and the original follow-up receipt in
[Personal banking access](../features/conversation.md#personal-banking-access).
It also reads the original [Cloud Browser input request](../features/conversation.md#cloud-browser-input-requests)
or [MCP form elicitation request](../features/conversation.md#mcp-form-elicitation-requests).
For [Cloud Browser authorization](../features/conversation.md#cloud-browser-authorization-and-usage-resets),
`Check status` reads back the original authorization request in its source chat.
`Check original reset` in
[failed-reply recovery](../features/conversation.md#failed-replies-and-recovery)
or an [inline reset card](../features/conversation.md#cloud-browser-authorization-and-usage-resets)
checks the same Codex account with the original idempotency key, reusing
that key for any safe replay. End each check within its attempt budget.

[For You custom directions](../features/for-you.md#directions-and-send-outcomes)
use the shared backoff while checking an unresolved send. A definitive
failure restores editing and the ordinary Send action with an actionless
Snackbar in the originating pane.

## Content reads

| State                                     | Presentation                                                                                                                                                                                                                                                                              |
| ----------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| First read, no usable data                | Start reading on entry. At 250ms of the same logical read, show a static skeleton in the content region. Count retry gaps and attempts in that interval. Keep app bar, Back and fixed action slots and gate data-dependent operations.                                                    |
| Refresh with usable data                  | Display that data immediately. Show the bar on a read when the last confirmation of persisted data is over ten minutes old unless a feature rule applies. Fresh memory-cache reads are silent. A shown bar stays through attempts and retry waits, ending on success or terminal failure. |
| Success                                   | Replace the result in place, record confirmation time, clear failure count and previous feedback. Keep filter, expansion and the visible item with its viewport offset. Confirm the entire current scope before showing an empty result.                                                  |
| Terminal failure, no usable data          | Replace the skeleton in the same content region with the shared load failure. Keep title, Back and search or filter. Retain the state until a new read of that scope or departure.                                                                                                        |
| Terminal refresh failure with usable data | End refresh, keep content, confirmed emptiness, usable partial results and edits. Show one Snackbar in the originating pane or panel. Clear it on scope change or subsequent success.                                                                                                     |

### Full-screen media skeletons

The [image viewer](../features/artifacts-and-sharing.md#image-viewer),
[video viewer](../features/artifacts-and-sharing.md#video-and-audio-playback),
and [PDF viewer](../features/artifacts-and-sharing.md#pdf-viewer)
share the app's only pulsing skeleton exception. At normal motion, the active
page's placeholder loops opacity from 100% to 60% and back to 100% over 1.6s,
with standard easing on each half and no visible text. With animations off,
keep the active placeholder at 100% opacity and center `Loading image…`,
`Loading video…`, or `Loading PDF…` inside it. Use `BodyMedium` in `OnSurface` with 8dp padding.
Allow wrapping and expand the fitted rectangle only as needed for the label,
within the viewport and the 260dp width limit.

On startup and after paging settles, announce the active loading label once
as a polite live region at the usual 250ms read threshold. Show the visible
label at that same point only with animations off. Adjacent placeholders
remain static at 100% opacity without text or announcements. A page that
becomes active starts pulsing at normal motion. All other content-read
skeletons stay static.

### Refresh priority

- Chat list snapshot uses the ten-minute rule and also shows the bar
  immediately on the third consecutive failure. With usable rows, Inbox,
  Archived and Muted refresh row indicators silently. Determine whether
  Unread has a usable result from its own confirmed unread snapshot.
- Starting a history page shows the bar immediately. History paging and
  synchronization share one bar below the conversation app bar. Paging wins
  the accessible label `Loading earlier messages…`. Other sync uses `Syncing messages…`.
  A third consecutive new-message sync failure shows the bar immediately.
  Active send, queue, processing, reply and recovery feedback
  can supersede a freshness-only bar before it appears. Once visible the bar
  completes the same read lifecycle as usual.
- Workspace search with partial results shows the bar after 250ms of waiting
  for the remaining scope, with label `Searching…`. A new query or result type
  has its own timer.
- Personal Instructions, workflow and connector screens, resource first
  pages, balances, model accounts and subscriptions use the shared read
  rules. A paged resource or artifact list that already has items uses
  `Couldn’t load more` at the list end after bounded failure, in 14/20sp
  supporting text with a 12dp gap. Keep existing items anchored and insert
  successful results there. Composer candidates, previews and access loss
  have local feedback. App updates use their own panel.

### Skeleton and progress geometry

Use the region's normal surface, insets, row or card structure and a
`SurfaceContainerHigh` fill. Keep light and dark geometry identical. Use 14dp-high text bars
with 8dp corners and the actual row's minimum height and padding. Tool
catalogs retain their 40dp leading area with 12dp corners and 12dp gap.
Tool details use 24dp title and 14dp body placeholders with 12dp gaps,
holding the workflow's 48dp tabs and bottom action slots.

In a conversation use two turns 20dp apart. User bubbles are 52 and 40dp
high with 16dp corners. Keep the real reply avatar and label row dimensions,
then 12dp name and 14dp text bars with 8dp text gaps. Keep loading, failure and
readback at the normal panel body height. Credits, model accounts, resources,
Instructions, and mail use the same card, field and explanation slots as
their resolved content.

Use an indeterminate Material 3 `LinearProgressIndicator` at the region
width with 4dp height and 2dp corners. The default `Primary` active segment
has at least 3:1 contrast with the `SecondaryContainer` track. Overlay the
content edge without taking its touches or layout height. Position below
the practical header or filters. Conversation, resources, accounts and balance
use the app bar edge. Mail uses the panel title edge.
Give the bar a read-specific accessibility label.

Use Compose `AnimatedVisibility` for the entire bar, with 150ms decelerating
fade in and 150ms accelerating fade out. Run the native strip while fading
out and stop loading semantics as the operation settles. A same-scope revival
during fade-out reverses from current alpha and retains phase. Take the bar
away with its scope on navigation. At reduced motion use an immediate,
static track and active segment with the same semantics.

### Empty and failure presentation

Empty uses the Okou seated illustration and a message for the current scope.
Full-page empty and load failure use the original region and center the group
horizontally. Use 16dp above and below the group and divide remaining space
above and below 2:3. In a panel align an empty group to the body start.

Use 24dp of bottom list padding for workspace search empty states without a
catalog header (completed keyword no-match views across all categories and empty
`Artifacts` and `Connectors` views). Measure the empty group from the body below
the shared category strip so equivalent empty states line up when switching
categories or clearing a keyword.

| Element | Empty                                                                                                                             | Terminal load failure                                                                                             |
| ------- | --------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------- |
| Art     | Static seated WebP, max 160 × 130dp or 112 × 91dp in compact height, panels, or constrained space                                 | Transparent kneeling-with-sign PNG at 978:793 aspect ratio, max width 160dp or 112dp in compact height and panels |
| Text    | `titleMedium` (16/24sp, weight 500), `OnSurface`. Add `bodyMedium` (14/20sp) supporting text 6dp below and action 8dp below text. | `Couldn’t load` in `titleMedium` (16/24sp, weight 500), `OnSurface`                                               |
| Gap     | 16dp between art and text, 12dp in compact height and panels                                                                      | Same 16/12dp gap                                                                                                  |

Use the same transparent art and frame in both themes. Dark theme draws a
soft edge beneath the original alpha contour at the rendered size, with
1dp blur and 38% `OnSurface`. Allow the text to wrap and shrink art when
needed. For very small empty regions use plain, start-aligned `titleMedium`
text (16/24sp, weight 500). In a list use 24dp top padding. Announce status
and actions. Illustrations are decorative.

Use full empty states for the four chat filters, completed workspace search
or Find, tool directories, an empty existing conversation, wholly empty
resources, empty chat connector first level, and both model accounts
unconnected. Use a local text state for an empty Project, an individual
resources section, one account, a workflow detail tab, a candidate or
reference list, a queue, or a single connector's accounts. Use a search
prompt before a query, welcome presentation for new chat, and branding for
workspace entry.

## Editing and saving

- Enable Save for valid input that differs from the latest confirmed value
  in the form actually submitted. For fields normalized at submission,
  compare the normalized value. A name must contain at least one
  non-whitespace character. Use trim for chat titles, Project and
  connector account names, preserving internal spacing. Use the [workflow
  editor rules](../features/workflows.md#workflow-editor) for its exact fields.
- On readback during editing, compare against the previous confirmed value.
  Replace the editor with the new value if untouched. With a local edit,
  preserve the whole input, cursor, selection and scroll. In both cases use
  the new confirmed value for Save eligibility and Discard. When they match,
  the edit is clean. Keep this update silent. Continuing after Discard
  confirmation restores editing focus, selection and scroll.
- For expensive comparisons, track actual edits and reconcile with the
  latest value after Undo or readback. Opening, focus, scroll and programmatic
  fills are presentation changes. Keep repeated full-document comparison
  and serialization off the input path.
- Creation can submit valid defaults. Immediate choices apply on a change
  of value. Repeated selection of the current value leaves it applied.
  Validate at submission, surface the first invalid field and keep the rest
  of the edit. Explicit field errors can appear on blur after an actual edit.
- In flight, retain the form, validation state, cursor or selection and
  scroll. Freeze the submission and prevent duplicates. Use the original
  action slot for progress copy and disable unavailable actions using native
  defaults. Close or show the confirmed result on success. Failure preserves
  the edit and restores eligibility based on the current value.

Use field supporting text for single-field validation and save failures.
For multi-field or fieldless actions use a 14/20sp status row 8dp above
the controls, measured for the longest status. Use supporting color for
reconciliation and `Error` for confirmed failure. Use the original button
for progress, or the status row for controls without a label. Keep the
feedback attached to the triggering scope and restore available focus.
See [outlined fields](components.md#outlined-fields-and-form-actions).

## Write results and reconciliation

Apply an explicit receipt to its original operation. If a timeout or
disconnect leaves an ordinary write unconfirmed, end the local attempt.
Remove only its optimistic change or retain the draft as specified. Preserve
the form and later edits. A local rollback cannot establish what the server
saved. Report only what is known. Continue normal sync and apply valid
receipts and events to the right resource.

When a decision depends on current permissions, stop presenting the old
value as effective. Reuse the existing read when needed on screen or on
reentry. Keep actions that require confirmed access unavailable until then.

A bounded retry requires a recoverable failure, an authorized
target, remaining budget, and a known-unexecuted attempt or the specific
safe-resend guarantee for an exception. Queries and normal sync leave the
write budget intact.

| Exception                                                                                                                                                                                                                                                                        | Original operation checked                                                                                                                           |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Send in an existing chat](../features/composer.md#send-and-queue), including [action-card follow-ups](../features/conversation.md#conversation-action-cards)                                                                                                                    | Original message receipt or delivery, safely resendable under deduplication or confirmed nonexecution. Follow-ups use their deterministic action ID. |
| [Standalone Project creation and Create and move](../features/inbox.md#project-management)                                                                                                                                                                                       | Original Project ID in both flows to confirm creation without creating a duplicate.                                                                  |
| [First send in a new chat](../features/composer.md#first-send-confirmation)                                                                                                                                                                                                      | Original chat, message, and any new Project. Reuse the in-memory submission and keep newer drafts.                                                   |
| [Share conversation](../features/conversation.md#share-conversation)                                                                                                                                                                                                             | Original share ID, selection, and audience. A resend keeps the original request.                                                                     |
| Codex usage reset from [failed-reply recovery](../features/conversation.md#failed-replies-and-recovery), an [inline reset card](../features/conversation.md#cloud-browser-authorization-and-usage-resets), or [Model accounts](../features/settings.md#model-accounts-and-quota) | Original idempotency key for the same account, consuming at most one allowance across retries.                                                       |
| [Connector authorization](../features/connectors.md#authorization)                                                                                                                                                                                                               | Original OAuth or device-code attempt and its confirmed account                                                                                      |
| [Cloud Browser authorization](../features/conversation.md#cloud-browser-authorization-and-usage-resets)                                                                                                                                                                          | Original request ID scoped to its source chat, with verified completion and authorization status.                                                    |
| [Personal banking access](../features/conversation.md#personal-banking-access)                                                                                                                                                                                                   | Current workspace banking status and evidence of a confirmed connect, save, or revoke. An explicit successful `Check status` can restore editing against the current grant after an ambiguous save or revoke. An uncertain `Continue` checks the original card event receipt.          |
| [Cloud Browser input requests](../features/conversation.md#cloud-browser-input-requests)                                                                                                                                                                                         | Check the original request and its completion before permitting another Apply or Cancel.                                                                                                                                                                                               |
| [MCP form elicitation requests](../features/conversation.md#mcp-form-elicitation-requests)                                                                                                                                                                                       | Check the original request and matching response event before allowing another answer or decline.                                                                                                                                                                                      |
| [Mail draft send and delete](../features/conversation.md#mail-draft-review) | Read the original draft with `Check status` and keep Send and Delete locked while the outcome is unresolved. Show sent or deleted from canonical status. After Outlook acknowledges a delete request, read back the original draft to confirm deletion or that the draft still exists. |
| [For You custom directions](../features/for-you.md#directions-and-send-outcomes) | Check the original destination and message IDs under shared automatic backoff while editing and Send stay locked. Resend the frozen submission only while the original identifiers can still prevent duplicates. |

Use actionable copy at the affected field, attachment, recovery card, operation
group or pane, following [error copy and formatting](#error-copy-and-formatting).
Express partial completion with confirmed effects and an
appropriate next action. Explain permission use in the feature that needs it.
After user cancellation return to the origin and preserve content and
selection. Announce meaningful change once with Android semantics, preserve
background focus, and use a field's error semantics when applicable.

## Snackbar and Undo

Use a Snackbar for a confirmed immediate Undo opportunity, an otherwise
invisible result without system feedback, or transient failure specified by
the feature. When the updated content, status or navigation already conveys
success, use that result as feedback. Use the Android system feedback when it
already supplies the outcome. Leave drafts, Project expansion persistence,
background auto-read and queue delivery silent under their business rules.

Show one Snackbar per originating pane. Confirmed errors queue in order,
then the newest still-valid Undo, then ordinary results. An error pauses the
Undo timer and the remaining time resumes after dismissal. An ordinary
result can be omitted while an error or Undo is present. Other local
status and refresh overlays can coexist. Leaving the originating pane's
view dismisses its hint, while a visible pane in two-pane layout keeps it.
When a modal takes over a pane's Snackbar, keep a single host and continue
the same timeout. When search replaces the Inbox in the left pane, retire
Inbox feedback and show search-owned feedback within the new left pane.
A definitive [new-chat first-send rejection](../features/composer.md#first-send-confirmation)
belongs to its originating detail pane through the transition from the pending
transcript back to the editor. Announce each rejection once while that pane
is visible.

Use a Material 3 inverse Snackbar: `InverseSurface`, `InverseOnSurface`,
`InversePrimary` action, 4dp corners and 6dp elevation. Inset at least
12dp per side with 480dp maximum width, 8dp above navigation safe bottom,
or 8dp above the FAB or composer. Queue failure belongs to the queue
panel bottom while open and the conversation bottom after close. Place
reading jump 8dp above the Snackbar. Its space is an overlay even when text wraps.

Use 14/20sp body with 16dp start and 14dp vertical padding, and 8dp end
padding without Dismiss. Undo is pill-shaped `labelLarge`. Dismiss has
a 24dp icon and circular state layer. Both use at least 48 × 48dp target.
Move the complete action group to the next line and align to end when
the body would have less than 8em of width at its scaled 14sp size. Use 2dp
inverse focus emphasis and native Snackbar motion. Default duration is
five seconds, extended by the system accessibility timeout.

Bind Undo to the exact account, workspace, object and operation. Show
`Undo` and `Dismiss` for the confirmed [eligible list actions](../features/inbox.md#list-writes-and-undo).
Closing, timing out, replacing the offer, or leaving the pane preserves the
committed action. Tapping Undo removes its offer and projects the reversal.
The reversal is a separate write with its own first attempt and bounded
budget under [Automatic retries](#automatic-retries). Retry only a
recoverable failure when repeating the write is safe, and honor a valid
`Retry-After` for the next eligible retry. On failure restore the latest
confirmation and show `Couldn’t undo the change.` once. If already confirmed
in the intended state, use that result. Preserve newer changes and other settings.
Return focus to the original visible row or current list only when focus was
inside the disappearing hint. Restore by normal sorting and stable anchors.

## Error copy and formatting

Use Material Design 3 UX writing conventions across all user-facing English
error and failure copy. Feature chapters inherit these patterns unless a
specific exception is documented.

| Scenario                               | Standard English pattern                                                                                                               |
| -------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------- |
| Single-action failure                  | `Couldn’t <verb>…` (natural spoken contraction; avoid `Could not …`, action-style `Unable to …`, and passive `could not`)              |
| Failed save or submit with kept input  | `Couldn’t <verb>[ <object>]. Your <changes / draft / name> is/are kept.` (avoid `still here`, `has been kept`, `is/are preserved`)     |
| Unconfirmed save                       | `Couldn’t confirm the change to <setting>.` Use this for shared failure paths too. A known rejection can say `Couldn’t save <target>.` |
| Background refresh failure with cache  | `Couldn’t refresh[ <object>]. Showing the last loaded <object>.` in a Snackbar                                                         |
| Uncached read or load-more failure     | `Couldn’t load[ <object>]` for initial/local read failure; `Couldn’t load more` for paged list tail failure                            |
| No browser available for external link | `Couldn’t open a browser.` in the feedback surface defined by [External links](layout-and-navigation.md#external-links)                |

- **End-of-sentence punctuation:** End complete sentences in Snackbars,
  form `supportingText`, banners, full-sentence read/action notices, and
  multi-sentence descriptions with a period (`.`). Omit the trailing period on
  centered empty or load-failure titles (such as `Couldn’t load`, `Couldn’t load
For You`, `Couldn’t load preview`, `Couldn’t load image`, `Couldn’t load PDF`,
`Couldn’t open PDF`), list-tail passive
  status (`Couldn’t load more`), inline diagram captions (`Couldn’t render this
diagram`), and short status badges (`Upload failed`, `Download failed`, `Check
failed`, `Image unavailable`, `Video unavailable`, `PDF unavailable`, `Source unavailable`).
- **Product proper nouns:** Consistently capitalize `Project`, `For You`,
  `Personal Instructions`, `Morning Brief`, and `Suggestions` in user-facing UI
  copy.
- **Apostrophes:** Use the typographic right single quotation mark `’`
  (`U+2019`) without backslash escaping in English Android string resources.

## Acceptance scenarios

- Start a read with no cache. At 250ms see a matching skeleton within the
  original scroll container. Exhaust retry and see a stable failure with
  title and Back. Let the next business read succeed and verify replacement
  of that content region. Repeat with a confirmed empty cache and a stale
  nonempty persisted cache. Let a directory snapshot expire on an open
  page and verify its content stays visible. Reenter with the read held and
  verify first-read feedback. Repeat with usable persisted chat data and
  verify it displays immediately on entry.
- Begin a permitted retry with a valid one-second `Retry-After`. Check
  that the next attempt waits one second and still counts toward its budget.
  Switch scope or revoke access during the wait and verify it ends there.
  Confirm a list action after a retry, tap Undo, and induce a recoverable
  connection failure before the reversal reaches the server. Verify the
  reversal follows its own bounded retry budget.
- Begin editing a saved value and receive a newer server value. Compare
  with the new baseline while preserving the original edit and selection.
  Test Save becoming disabled on equality, confirmed Discard, and a
  lost response with the edit retained.
- Archive a row, receive confirmation, and trigger an error while Undo
  is showing. Verify the error replaces it temporarily, Undo resumes its
  remaining accessible duration, and a long message reflows without
  changing the list range or scroll anchor.

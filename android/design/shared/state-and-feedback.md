# State and feedback

## Data patterns

Choose one data pattern per operation and scope requests, results, and timers
to the signed-in account, workspace, and target object or query. Apply results
only while that scope remains current and authorized.

| Pattern                                        | Criteria and representative surfaces                                                                                                                                                                                                                                                                     |
| ---------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Persistent cache, sync, and optimistic changes | Primary workspace navigation, messages, and member configuration whose confirmed content and confirmed empty states must survive process restart (chats, Projects, history, resources, preferences, accounts, balances, quotas).                                                                         |
| Ten-minute memory cache and confirmed updates  | [Catalog and settings memory cache](#catalog-memory-cache) for workspace catalogs, analytics, permissions, automations, and secondary panels that refresh silently while fresh and reload cold after expiry (declared per feature chapter).                                                              |
| Process-memory cache by event or run           | Derived per-turn conversation metadata such as [follow-ups](../features/conversation.md#completion-and-follow-ups) and settled [Credit usage](../features/conversation.md#credit-usage), refreshed on resync and cleared on access loss.                                                                 |
| Bundled offline asset in process memory        | Static app-bundled data such as [Open source licenses](../features/settings.md#open-source-licenses), loaded on first entry independent of workspace or network state.                                                                                                                                   |
| On-demand query                                | Interactive search queries ([Workspace search](../features/workspace-search.md), [Find messages](../features/conversation.md#find-messages)) retaining usable results for the same query and reporting partial failures.                                                                                 |
| One operation with bounded retry               | Single-item previews, link/access checks, exports, and mounted [conversation action cards](../features/conversation-cards.md#conversation-action-cards), [Cloud Browser previews](../features/conversation-cards.md#cloud-browser-session-preview), and [Mail draft review](../features/mail-review.md). |
| Local view state                               | Filters, expanded Projects, scroll and reading positions (scoped by account/workspace). Read markers are synchronized server business data.                                                                                                                                                              |

- **Cache-first display and revocation:** Display matching persisted data
  immediately once account and workspace are identified; confirmed empty states
  count as usable data. Refresh in the background on feature triggers.
  Confirmed loss of access or deletion clears affected UI and cache, cancels
  retries, and blocks stale responses. Write rejections on still-readable
  resources keep authorized content visible. Local cache-storage read/write
  errors stay silent in the UI while keeping in-memory confirmed data usable.
- **Disposable media cache:** Cached media bytes (images, thumbnails, video,
  audio, PDFs) are application-owned disposable caches separate from
  permission-scoped business snapshots; they survive restarts and auth changes
  and load without account credentials, while canonical server resolution still
  enforces current revisions and access revocation.
- **Optimistic projections:** Show predictable local edits immediately, keep
  unconfirmed reversible projections and pending sends in memory, and persist
  confirmed results. Appearance, drafts, and draft attachments intentionally
  retain their local values on sync failure.

## Catalog memory cache

Feature chapters that opt into the ten-minute memory cache scope each snapshot
by account, workspace, and read range (such as query, tab, or time zone), and
measure its ten-minute lifetime from the last successful read or confirmed
write:

- On entry with a valid snapshot, display it immediately and refresh silently
  (coalescing overlapping requests). Filter loaded catalogs locally (or by
  query for workspace artifacts).
- If a snapshot expires while the page stays open, retain visible content. On
  reentry after expiry, treat the load as a cold
  [first read](#content-reads) (unlike persisted chat/history caches, which
  stay displayable at any age).
- Terminal refresh failure keeps visible content, position, and edits and shows
  one Snackbar in the originating pane. Invalidated access clears the affected
  cache immediately.

## Automatic retries

Keep at most one active attempt per operation and scope, retrying only while
the operation remains valid, the failure is recoverable, and replay is safe:

- **Default bounded budget:** 3 attempts total (`3s` wait before each retry).
  Terminal errors or budget exhaustion settle the attempt.
- **Ongoing backoff:** `3, 3, 6, 12, 24, 48s`, then `48s` repeating—used for
  recoverable chat-list/history sync, safe message resends, and pre-workspace
  discovery. Ends on success, access loss, scope closure, or process exit.
- **Server delay:** Honor a valid `Retry-After` header for the next eligible
  automatic retry while preserving the backoff step and attempt budget.
- **Auth invalidation:** Cancel affected pending attempts and timers, routing
  to sign-in (expired session), access recovery (workspace/chat/resource
  denial), or account reauthorization.

Standard app, catalog, list, detail, and conversation action-card reads recover
through automatic business triggers (entry, foreground return, realtime resync)
and show **no manual retry button**. Manual retry exceptions for standard app
operations are explicitly limited to:

1. Eligible [attachment uploads](../features/composer.md#attachments),
2. [Rejected sends in an existing chat](../features/composer.md#send-and-queue),
3. [App update checks and
   downloads](../features/app-updates.md#check-and-download-states),
4. [Gmail draft read timeouts](../features/mail-review.md#gmail-read-timeouts),
5. [Sent image attachment reads](../features/conversation.md#sent-attachments).

This restriction does not apply to **interactive external sessions and explicit
user-initiated restarts** that intentionally do not reconnect or poll in the
background: live remote-host tunnels and streams ([Remote
sessions](../features/remote-sessions.md#recovery-and-back), [System
usage](../features/computers.md#new-chat-and-system-usage)), [authenticated
in-app
WebView](layout-and-navigation.md#authenticated-first-party-in-app-webview) page
reloads, expired provider sign-in restarts ([Model
accounts](../features/models.md#subscriptions-and-limits)), and explicit setup
checks ([Connect a computer](../features/computers.md#connect-a-computer)).

Forms reuse `Save` whenever edits are submittable. A bounded manual **status
check** (`Check status` / `Check original reset`) is allowed only where a
feature reconciles an irreversible, credit-consuming, or server-in-progress
write while keeping new submissions locked: [Mail draft
review](../features/mail-review.md), server-reported `Applying` [Cloud Browser
input requests](../features/conversation-cards.md#cloud-browser-input-requests),
and Codex usage resets ([failed-reply
recovery](../features/conversation.md#failed-replies-and-recovery) or [inline
reset
cards](../features/conversation-cards.md#cloud-browser-authorization-and-usage-resets)).
[For You custom directions](../features/for-you.md#directions-and-send-outcomes)
use shared ongoing backoff while unresolved and restore editing + `Send` with an
actionless Snackbar on definitive failure.

## Content reads

| State                                     | Presentation                                                                                                                                                                                        |
| ----------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| First read, no usable data                | Start on entry. After `250ms` (including retry waits), show a skeleton in the content region. Keep app bar, Back, and fixed action slots while disabling data-dependent actions.                    |
| Refresh with usable data                  | Show data immediately. Show the top progress bar if persisted data is older than ten minutes (unless overridden below); fresh memory-cache refreshes stay silent. Keep a visible bar until settled. |
| Success                                   | Replace in place, record confirmation time, and clear errors. Preserve filter, expansion, and visible scroll anchor. Confirm the whole scope before displaying an empty state.                      |
| Terminal failure, no usable data          | Replace the skeleton with the shared load failure (`Couldn’t load`) inside the same bounds, keeping title, Back, and search/filter intact until the next automatic read or departure.               |
| Terminal refresh failure with usable data | Stop refresh, preserve content/emptiness/edits, and show one Snackbar in the originating pane or panel. Clear on scope change or next success.                                                      |

### Full-screen media skeletons

The [image](../features/media-viewers.md#image-viewer),
[video](../features/media-viewers.md#video-and-audio-playback),
[PDF](../features/media-viewers.md#pdf-viewer), and
[presentation](../features/media-viewers.md#presentation-viewer) viewers shimmer
with the rest of the app: the active page's placeholder carries the shared
shimmer below, with no visible text. With animations off, it also centers
`Loading image…`, `Loading video…`, `Loading PDF…`, or `Loading preview…`
(`bodyMedium` `OnSurface`, `8dp` padding, expanding up to `260dp` width if
needed). Announce the active label politely once at `250ms` on entry or pager
settle. Adjacent pager placeholders stay static and silent.

### Refresh priority

- **Chat list:** Refreshes silently, however old its rows are, and never shows a
  progress bar. The third consecutive failure puts up one
  [notice with `Retry`](../features/inbox.md#reads-and-local-state). Row indicators
  report theirs only in Unread, which depends on its own confirmed snapshot.
- **Conversation history:** Uses the ten-minute rule on the shared top progress
  bar (`Syncing messages…`), plus immediate display on a third consecutive sync
  failure. Active send, queue, processing, reply, or recovery UI can supersede
  a freshness-only bar before it appears.
- **Workspace search:** With partial results, show the bar after `250ms`
  (`Searching…`), resetting timers per query or category.
- **Paged list tails:** A paged resource or artifact list that already has
  items shows `Couldn’t load more` (`bodyMedium`, `12dp` gap) at the tail after
  bounded failure without shifting existing items.

### Skeleton and progress geometry

- **Skeletons:** Match the resolved surface, insets, and row/card heights using
  the Web `skeleton` grey, `14dp` text bars (`8dp` corners), `40dp` tool tile
  placeholders (`12dp` corners, `12dp` gap), and `24dp` detail title bars.
  Conversation skeletons show two turns `20dp` apart (`52dp` and `40dp` user
  bubbles with `16dp` corners, reply identity row, `12dp` name bar, `14dp` text
  bars with `8dp` gaps).
- **Shimmer:** As on iOS, every skeleton block on screen shimmers as one: a
  soft band of the page's `Background`, slanted `12°`, crosses all blocks
  together every `1.6s`, drawn in window coordinates so separate blocks share
  one band. With reduced motion nothing travels: the blocks breathe between
  `100%` and `70%` opacity over `2s`.
- **Progress bar:** Full-width indeterminate Material 3
  `LinearProgressIndicator` (`4dp` height, `2dp` corners, `Primary` (ink) active /
  `SecondaryContainer` track, `>= 3:1` contrast) overlaid at the top content edge
  without consuming layout height or touches (below app bar or filter strip;
  below panel title in Mail). Fade in over `150ms` decelerating and out over
  `150ms` accelerating (reversing cleanly on revival; static track/segment at
  reduced motion) with a read-specific accessibility label.

### Empty and failure presentation

Center full-page empty and terminal-load-failure states horizontally inside the
content region (`16dp` vertical padding, remaining vertical space split `2:3`
above/below; start-aligned inside panels). Workspace search empty states
without a catalog header use `24dp` bottom list padding measured below the
shared category strip so equivalent empty states stay aligned across category
switches.

Both are drawn as iOS `OkouEmptyState`, as quiet as the Web's load error:

| Element | Empty                                                                                         | Terminal load failure               |
| ------- | --------------------------------------------------------------------------------------------- | ----------------------------------- |
| Mark    | A `24dp` muted glyph (`search` by default) on a `52dp` `FillHover` circle; decorative         | The same mark with `update`         |
| Text    | `17sp` Medium `OnSurface` title, optional `15sp` `OnSurfaceVariant` description, `16dp` apart | `Couldn’t load` title; never red    |
| Actions | At most one or two compact tonal buttons, `16dp` below the text                             | `Try again`, `16dp` below the title |
| Width   | At most `300dp` wide inside `24dp` of padding                                                 | Same                                |

Where the region has no room for the mark, the text stands alone at the leading
edge, as iOS's empty list rows. Use full empty states for chat filters,
completed search/Find, tool directories, empty existing chats, wholly empty
resources, and wholly unconnected model accounts; use local text states for
empty Projects, single resource sections, workflow detail tabs, candidate lists,
queues, or a single connector's accounts.

## Editing and saving

- Enable `Save` only for valid input differing from the latest confirmed value
  (comparing normalized/trimmed values where submission normalizes them—such as
  chat titles, Project names, and connector account names). Creation forms may
  submit valid defaults; immediate choices apply on change.
- **Concurrent readback:** Replace untouched editors silently with newer
  confirmed server values; when local edits exist, preserve input, cursor,
  selection, and scroll while updating the comparison baseline for `Save` and
  `Discard` (becoming clean silently if equal). Cancelling Discard restores
  editor focus, selection, scroll, and keyboard.
- **Validation and submission:** Validate on submit (and optionally on blur
  after an actual edit), focusing the first invalid field while keeping other
  edits. In flight, freeze submission, keep form/scroll/cursor intact, show
  progress in the original action slot, and disable unavailable controls.
  Failure keeps edits and restores `Save` eligibility.
- Use the field's supporting-text slot for single-field errors, or a
  `bodyMedium` status row `8dp` above actions for multi-field/fieldless actions
  (`OnSurfaceVariant` for reconciliation and temporary read/check failures,
  `Error` for confirmed write failures).

## Write results and reconciliation

Apply receipts only to their originating operation. When an ordinary write ends
without confirmation (timeout/disconnect), end the local attempt, revert only
its optimistic projection (or retain the draft as specified), preserve later
edits, report only what is known, and let normal sync converge. When a control
depends on current permissions, stop presenting the stale value as effective
until re-confirmed.

Bounded write retries require a recoverable failure, authorized target,
remaining budget, and either known non-execution or one of these documented
safe-reconciliation exceptions:

| Exception                                                                                                                                                                                                                                          | Reconciliation contract                                                                                                            |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| [Send in an existing chat](../features/composer.md#send-and-queue)                                                                                                                                                                                 | Original message receipt/deduplication or confirmed non-execution.                                                                 |
| [Project creation and Create and move](../features/inbox.md#project-management)                                                                                                                                                                    | Original Project identity to confirm creation without duplicates.                                                                  |
| [First send in a new chat](../features/composer.md#first-send-confirmation)                                                                                                                                                                        | Original chat, message, and optional new Project submission while preserving newer follow-up drafts.                               |
| [Conversation sharing](../features/sharing.md#conversation-sharing)                                                                                                                                                                                | Original share identity, message selection, and visibility scope.                                                                  |
| Codex usage reset ([recovery](../features/conversation.md#failed-replies-and-recovery), [inline card](../features/conversation-cards.md#cloud-browser-authorization-and-usage-resets), [accounts](../features/models.md#subscriptions-and-limits)) | Original idempotency key for the same account so retries consume at most one reset allowance.                                      |
| [Connector authorization](../features/connectors.md#authorization)                                                                                                                                                                                 | Original OAuth or device-code attempt and confirmed account receipt.                                                               |
| [Cloud Browser input requests](../features/conversation-cards.md#cloud-browser-input-requests)                                                                                                                                                     | Keep `Check status` while server-reported `Applying` continues.                                                                    |
| [Mail draft send and delete](../features/mail-review.md)                                                                                                                                                                                           | Reconcile with `Check status` while Send/Delete remain locked; confirm Outlook deletes via post-delete readback.                   |
| [For You custom directions](../features/for-you.md#directions-and-send-outcomes)                                                                                                                                                                   | Reconcile original destination/message under ongoing backoff while locked; resend only while identifiers still prevent duplicates. |

Ordinary [conversation action
cards](../features/conversation-cards.md#conversation-action-cards) use
deterministic event IDs for safe user-initiated retry without background polling
or automatic post-failure follow-up retries.

## Snackbar and Undo

Use a Material 3 Snackbar host restyled as the iOS feedback card: a flat
`FloatingControl` card with `OnSurface` content, `20dp` corners and no line
(`5s` default duration extended by accessibility timeout; a Snackbar with
Dismiss stays until dismissed). Use it only for: (1) a confirmed Undo
opportunity, (2) an otherwise invisible result lacking system feedback, or (3) a
transient failure specified by the feature. Leave visible outcomes, drafts,
Project expansion, auto-read, and queue delivery silent.

- **Queueing and placement:** Show one Snackbar per originating pane, queuing
  confirmed errors first, then the newest still-valid Undo (pausing and
  resuming its remaining duration across interrupting errors), then ordinary
  results. Inset `>= 12dp` horizontally (`480dp` max width), `8dp` above the
  safe bottom, the Inbox bottom bar, or composer (placing reading jump `8dp`
  above the Snackbar)
  as an overlay without changing scroll ranges. Leaving a pane dismisses its
  Snackbar; two-pane peers keep theirs; modal takeovers keep one shared host
  and timer.
- **Layout:** At least `48dp` tall with `12dp` leading padding (`2dp` trailing
  where a control takes the edge for its own target, else `12dp`): an optional
  `16dp` `MutedForeground` glyph centred on the first line (`8dp` gap), one
  Subheadline (`15sp`) Medium message, a SemiBold `OnSurface` `Undo` text
  action, and a `16dp` Dismiss ✕ (each `>= 48 × 48dp` target), wrapping
  actions to a second end-aligned line when the row leaves the text too little
  room. iOS's spinner and horizontal-swipe dismissal are not drawn.
- **Undo semantics:** Scope Undo to exact account, workspace, object, and
  operation for [eligible list writes](../features/inbox.md#list-writes-and-undo).
  Dismissal or timeout preserves the committed action. Tapping `Undo` removes
  the offer, projects the reversal, and runs a separate bounded-retry write; on
  failure, restore confirmed state and show `Couldn’t undo the change.` once.
  Restore focus to the row or list only if focus was inside the Snackbar.

## Error copy and formatting

Use Material Design 3 UX writing conventions across all user-facing English
error and failure copy unless a feature documents an explicit exception:

| Scenario                               | Standard English pattern                                                                                                           |
| -------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| Single-action failure                  | `Couldn’t <verb>…` (spoken contraction; avoid `Could not …`, `Unable to …`, or passive `could not`)                                |
| Failed save/submit with kept input     | `Couldn’t <verb>[ <object>]. Your <changes / draft / name> is/are kept.` (avoid `still here`, `has been kept`, `is/are preserved`) |
| Unconfirmed save                       | `Couldn’t confirm the change to <setting>.` (or `Couldn’t save <target>.` for a known rejection)                                   |
| Background refresh failure with cache  | `Couldn’t refresh[ <object>]. Showing the last loaded <object>.` in a Snackbar                                                     |
| Uncached read or load-more failure     | `Couldn’t load[ <object>]` for initial/local read failure; `Couldn’t load more` for paged list tail failure                        |
| No browser available for external link | `Couldn’t open a browser.`                                                                                                         |

- **Punctuation:** End complete sentences (Snackbars, field supporting text,
  banners, multi-sentence notices) with a period (`.`). Omit trailing periods
  on centered empty/load-failure titles (`Couldn’t load`, `Couldn’t load For
You`, `Couldn’t load preview`, `Couldn’t load image`, `Couldn’t load PDF`,
  `Couldn’t open PDF`), tail passive statuses (`Couldn’t load more`), inline
  diagram captions (`Couldn’t render this diagram`), and short status badges
  (`Upload failed`, `Download failed`, `Check failed`, `Image unavailable`,
  `Video unavailable`, `PDF unavailable`, `Source unavailable`).
- **Product proper nouns:** Always capitalize `Project`, `For You`,
  `Personal instructions`, `Morning Brief`, and `Suggestions`.
- **Apostrophes:** Use the typographic right single quotation mark `’`
  (`U+2019`) in English UI copy.

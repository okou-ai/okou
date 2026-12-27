# State and feedback

## Data patterns

Choose one data pattern per operation and scope requests, results, and timers
to the signed-in account, workspace, and target object or query. Apply results
only while that scope remains current and authorized.

| Pattern                                        | Criteria and representative surfaces                                                                                                                                                                                                                                                                     |
| ---------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Persistent cache, sync, and optimistic changes | Primary workspace navigation, messages, and member configuration whose confirmed content and confirmed empty states must survive process restart (chats, Projects, history, resources, preferences, accounts, balances, quotas).                                                                         |
| Workspace / catalog memory cache               | [Catalog and settings memory cache](#catalog-memory-cache) (or reactive workspace resource graph) for workspace catalogs, analytics, permissions, automations, and secondary panels that refresh silently while fresh and reload on expiry or invalidation.                                             |
| Process-memory cache by event or run           | Derived per-turn conversation metadata such as [follow-ups](../features/conversation.md#completion-and-follow-ups) and settled [Credit usage](../features/conversation.md#credit-usage), refreshed on resync and cleared on access loss.                      |
| Bundled offline asset in process memory        | Static app-bundled data such as [Open source licenses](../features/settings.md#open-source-licenses), loaded on first entry independent of workspace or network state.                                                                                                              |
| On-demand query                                | Interactive search queries ([Workspace search](../features/workspace-search.md), [Find messages](../features/conversation.md#find-messages)) retaining usable results for the same query and reporting partial failures.                                       |
| One operation with bounded retry               | Single-item previews, link/access checks, exports, and mounted [conversation action cards](../features/conversation-cards.md#conversation-action-cards), [Cloud Browser previews](../features/conversation-cards.md#cloud-browser-session-preview), and [Mail draft review](../features/mail-review.md). |
| Local view state                               | Filters, expanded Projects, scroll and reading positions (scoped by account/workspace). Read markers are synchronized server business data.                                                                                                                                                              |

- **Cache-first display and revocation:** Persist only server-confirmed
  snapshots and events so a retry never saves a local guess as authoritative
  data. Display matching persisted data immediately once account and workspace
  are identified; confirmed empty states count as usable data. Refresh in the
  background on feature triggers. Confirmed loss of access or deletion clears
  affected UI and cache, cancels retries, and blocks stale responses. Write
  rejections on still-readable resources keep authorized content visible. Local
  cache-storage read/write errors stay silent in the UI while keeping in-memory
  confirmed data usable.
- **Disposable media and file caches:** Cached media and attachment bytes
  (images, thumbnails, video, audio, PDFs) are application-owned disposable
  caches separate from permission-scoped business snapshots; canonical server
  resolution still enforces current revisions and access revocation.
- **Optimistic projections:** Show predictable local edits immediately, keep
  unconfirmed reversible projections and pending sends in memory outside the
  confirmed cache, and persist confirmed results. Appearance, drafts, and draft
  attachments intentionally retain their local values on sync failure.

### Platform differences (Data patterns and caching)

- **Android:** Secondary catalogs, analytics, permissions, automations, and
  settings panels use the explicit ten-minute
  [catalog memory cache](#catalog-memory-cache). Disposable media bytes persist
  on disk across restarts and auth changes without account credentials.
- **iOS:** Workspace-scoped endpoints (user models, feature switches, Projects,
  remote devices, and For You) live in a reactive workspace resource graph
  invalidated by realtime signals, foreground resume, and explicit reloads
  rather than a uniform ten-minute TTL across all secondary catalogs.
  Disposable file bytes are cached per workspace (`256 MB` / `64` entries) and
  shared across uploads, cards, and previews.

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
  one [floating feedback bar](#floating-feedback-and-undo) in the originating
  pane. Invalidated access clears the affected cache immediately.

## Automatic retries

Keep at most one active attempt per operation and scope, retrying only while
the operation remains valid, the failure is recoverable, and replay is safe:

- **Default bounded budget:** `3` attempts total for recoverable read and
  proven-unexecuted-write failures. Terminal errors or budget exhaustion settle
  the attempt.
- **Ongoing foreground backoff:** `3, 3, 6, 12, 24, 48s`, then `48s`
  repeating—used on both platforms for recoverable realtime connection and
  channel failure recovery, and on Android for chat-list/history sync, safe
  message resends, and pre-workspace discovery (on iOS, list/history sync uses
  bounded `1s`/`3s` read recovery and failed pending message sends offer manual
  retry). Pauses in background and ends on success, access loss, scope closure,
  or process exit.
- **Server delay:** Honor a valid `Retry-After` header for the next eligible
  automatic retry while preserving the backoff step and attempt budget.
- **Auth invalidation:** Cancel affected pending attempts and timers, routing
  to sign-in (expired session), access recovery (workspace/chat/resource
  denial), or account reauthorization.

Standard app, catalog, list, detail, and conversation action-card reads recover
through automatic business triggers (entry, foreground return, realtime resync)
rather than requiring manual reload loops. On Android, standard reads show
**no manual retry button**; manual retry exceptions for standard app operations
are explicitly limited to:

1. Eligible [attachment uploads](../features/composer.md#attachments),
2. [Rejected sends in an existing chat](../features/composer.md#send-and-queue),
3. [App update checks and
   downloads](../platform/android/app-updates.md#check-and-download-states),
4. [Gmail draft read timeouts](../features/mail-review.md#gmail-read-timeouts),
5. [Sent image attachment reads](../features/conversation.md#sent-attachments),
6. [Inbox list load and refresh recovery](../features/inbox.md#reads-and-local-state),
7. [For You first-read failure](../features/for-you.md#loading-empty-and-access),
8. [Gmail workflow trigger read failures](../features/conversation-cards.md#gmail-workflow-triggers),
9. [Conversation cold-load and sync-failure recovery](../features/conversation.md#reading-and-live-history),
10. [Artifact, media, and result-card cover previews](../features/artifacts.md#preview-framing-and-containers)
    (see also [Result cards](../features/conversation-cards.md#result-cards)),
11. [Workflow import result-read retries](../features/workflows.md#catalog-and-detail),
12. [One-run Gmail attachment unavailable reads](../features/conversation-cards.md#one-run-gmail-attachments)
    (reusing `Check status` for both unavailable reads and unconfirmed writes),
13. [Composer Chrome profile reads](../features/composer.md#at-sign-mention-suggestions).

This restriction does not apply to **interactive external sessions and explicit
user-initiated restarts** that intentionally do not reconnect or poll in the
background: live remote-host tunnels and streams ([Remote
sessions](../features/remote-sessions.md#recovery-and-back),
[System usage](../features/computers.md#new-chat-and-system-usage)),
[authenticated in-app
WebView](layout-and-navigation.md#authenticated-first-party-in-app-webview)
page reloads, launch-time session initialization retries without a session
([Workspace](../features/workspace.md#restore-or-select-a-workspace)), expired
provider sign-in restarts ([Model
accounts](../features/models.md#subscriptions-and-limits)), and explicit setup
checks ([Connect a computer](../features/computers.md#connect-a-computer)).

Forms reuse `Save` whenever edits are submittable. A bounded manual **status
check** (`Check status` / `Check original reset`) is used where a feature
reconciles an irreversible, credit-consuming, unconfirmed, or
server-in-progress write: [Mail draft review](../features/mail-review.md),
server-reported `Applying` [Cloud Browser input
requests](../features/conversation-cards.md#cloud-browser-input-requests),
Codex usage resets ([failed-reply
recovery](../features/conversation.md#failed-replies-and-recovery)
or [inline reset
cards](../features/conversation-cards.md#cloud-browser-authorization-and-usage-resets)),
[Gmail workflow triggers](../features/conversation-cards.md#gmail-workflow-triggers),
[one-run Gmail attachments](../features/conversation-cards.md#one-run-gmail-attachments)
(reusing `Check status` for both unconfirmed writes and unavailable reads on
Android and iOS),
unconfirmed [Stop](../features/composer.md#queue-and-stop) (keeping `Stop
again` available alongside `Check status`), non-replayable iOS
[first-send confirmation](../features/composer.md#first-send-confirmation), and
unconfirmed iOS [MCP form elicitation
submissions](../features/conversation-cards.md#mcp-form-elicitation-requests)
(keeping new submissions locked everywhere except unconfirmed Stop).
[For You custom
directions](../features/for-you.md#directions-and-send-outcomes)
use shared ongoing backoff while unresolved on Android (iOS runs a single
deduplicated attempt without ongoing backoff) and restore editing + `Send` with
an actionless feedback bar on definitive failure.

### Platform differences (Automatic retries)

- **Android:** Bounded retries wait `3s` before each retry (`3` attempts total)
  and replace the default wait with a valid `Retry-After` delay. Standard
  content reads omit manual retry buttons outside the explicit exceptions and
  interactive sessions listed above.
- **iOS:** Bounded read retries wait `1s` then `3s` (`3` attempts total) and
  honor `Retry-After` via `max(delay, Retry-After)` up to `60s` (abandoning the
  foreground attempt if `Retry-After` exceeds `60s`). Failed read surfaces
  currently offer a quiet `Try again` or `Retry` action on empty/error screens,
  inline load-error rows, and sync-failure feedback, and `Check status` on
  unavailable or unconfirmed
  [Cloud Browser session](../features/conversation-cards.md#cloud-browser-session-preview),
  [MCP elicitation](../features/conversation-cards.md#mcp-form-elicitation-requests),
  [one-run Gmail attachment](../features/conversation-cards.md#one-run-gmail-attachments),
  and [Codex usage reset](../features/conversation-cards.md#cloud-browser-authorization-and-usage-resets)
  cards.

## Content reads

| State                                     | Presentation                                                                                                                                                                                          |
| ----------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| First read, no usable data                | Start on entry. After the platform reveal delay (including retry waits), show a skeleton in the content region—never a bare spinner on an empty page. Keep app bar, Back, and fixed action slots while disabling data-dependent actions. |
| Refresh with usable data                  | Show data immediately. Keep fresh memory-cache and routine chat-list refreshes silent; show progress only where a staleness or query threshold applies, keeping a visible indicator until settled.    |
| Success                                   | Replace in place, record confirmation time, and clear errors. Preserve filter, expansion, and visible scroll anchor. Confirm the whole scope before displaying an empty state.                        |
| Terminal failure, no usable data          | Replace the skeleton with the quiet shared load failure (`Couldn’t load`) inside the same bounds, keeping title, Back, and search/filter intact until the next automatic read, retry, or departure.   |
| Terminal refresh failure with usable data | Stop refresh, preserve content/emptiness/edits, and show one [floating feedback bar](#floating-feedback-and-undo) in the originating pane or panel. Clear on scope change or next success.            |

### Full-screen media skeletons

Currently implemented on Android. The [image](../features/media-viewers.md#image-viewer),
[video](../features/media-viewers.md#video-and-audio-playback),
[PDF](../features/media-viewers.md#pdf-viewer), and
[presentation](../features/media-viewers.md#presentation-viewer)
viewers shimmer with the rest of the app: the active page's placeholder carries
the shared shimmer below, with no visible text. With animations off, it also
centers `Loading image…`, `Loading video…`, `Loading PDF…`, or
`Loading preview…` (`bodyMedium` `OnSurface`, `8dp` padding, expanding up to
`260dp` width if needed). Announce the active label politely once at `250ms` on
entry or pager settle. Adjacent pager placeholders stay static and silent. On
iOS, media viewers instead show a quiet inline spinner with `Loading result…`
(images, audio, PDFs, and files) or `Loading page…` (hosted web previews), or a
centered spinner over the video and adjacent image-pager stages.

### Refresh priority

- **Chat list:** Refreshes silently, however old its rows are, and never shows a
  top progress bar. On Android, the third consecutive failure puts up one
  [notice with `Retry`](../features/inbox.md#reads-and-local-state);
  on iOS, sync failures surface after `300ms`. Row indicators report theirs
  only in Unread, which depends on its own confirmed snapshot.
- **Conversation history (Android):** Uses the ten-minute rule on the shared
  top progress bar (`Syncing messages…`), plus immediate display on a third
  consecutive sync failure. Active send, queue, processing, reply, or recovery
  UI can supersede a freshness-only bar before it appears.
- **Workspace search:** With partial results, show progress after `250ms`
  (`Searching…`), resetting timers per query or category.
- **Paged list tails:** A paged resource or artifact list that already has
  items shows `Couldn’t load more` (`15`-unit supporting text, `12`-unit gap)
  at the tail after bounded failure without shifting existing items.

### Skeleton and progress geometry

- **Skeletons (shared):** Match the resolved surface, insets, and row/card
  heights using the Web `skeleton` grey. Conversation skeletons show two
  exchanges `24` apart: trailing `40`-tall user bubbles (`60%` / `45%` wide,
  `14` corners) and reply blocks under a `28` avatar block (`8` corners) with
  `16`-tall text bars (`8` corners, `8` gaps); Android catalogs also use `44dp`
  tool tile placeholders (`27%` corners, `12dp` gap) and reserve the detail
  title’s line height at the current font scale.
- **Shimmer (shared):** A soft band of the page's `Background` (`40%` width,
  `60%` lift), slanted `12°`, sweeps across skeleton blocks every `1.6s` (on
  Android, separate blocks read one shared clock in window coordinates so they
  share one band; on iOS, each skeleton group runs a `1.6s` masked linear
  sweep). With reduced motion nothing travels: on Android blocks stay static
  with no shimmer band or opacity pulse (on iOS they breathe between `100%` and
  `70%` opacity over `2s`).
- **Platform differences (Loading and progress):**
  - **Android:** First-read skeletons reveal after `250ms`. When a page waits
    for several reads, keep the same deadline and visible placeholders until
    the content or a failure takes their place. Keep known search
    and filter controls in place while data loads, disabling unavailable
    actions. Match the first group heading, leading and trailing slots, and
    card action area. Decorative placeholders have no actions. Allow real
    text to wrap and optional rows to appear or disappear. Refresh progress
    overlays a full-width indeterminate Material 3 `LinearProgressIndicator`
    (`4dp` height, `2dp` corners, `Primary` ink active / `SecondaryContainer`
    track, `>= 3:1` contrast) at the top content edge without consuming layout
    height or touches (below app bar or filter strip; below panel title in
    Mail), fading in and out over `150ms` (`press`, static at reduced motion)
    with a read-specific accessibility label.
  - **iOS:** Chat first-load skeletons reveal after `100ms`; list, sheet, and
    card inline reads use a quiet muted spinner + label row, and in-flow
    status/problem lines use a hairline status banner card (never red, never
    tinted fill). Routine sync stays silent and shows floating sync-failure
    feedback only after `300ms`.

### Empty and failure presentation

Center empty and terminal-load-failure states horizontally and vertically inside
their available content or panel bounds (with `16dp` vertical padding on Android
read-failure and empty views, and `24`-unit padding on the shared empty-state
layout). Workspace search
empty states without a catalog header use `24`-unit bottom list padding
measured below the shared category strip so equivalent empty states stay
aligned across category switches.

Both platforms share the quiet empty-state layout:

| Element | Empty                                                                                             | Terminal load failure                                                                                   |
| ------- | ------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------- |
| Mark    | A `24`-unit muted glyph (`search` by default) on a `52`-unit `state-hover` circle; decorative     | The same mark (Android default `circle-alert`, or surface-specific icon)                                |
| Text    | `17` Medium primary foreground title, optional `15` muted description, `16` below the mark        | `Couldn’t load` title; never red                                                                        |
| Actions | At most one or two compact actions (`16` below text; tonal on Android, outline on iOS)            | Optional `Try again` (`16` below title) only where manual retry applies; omitted on automatic-only reads |
| Width   | At most `300` wide inside `24` of padding                                                         | Same                                                                                                    |

Where the region has no room for the mark, the text stands alone at the leading
edge. Use full empty states for chat filters, completed search/Find, tool
directories, empty existing chats, wholly empty resources, and wholly
unconnected model accounts; use local text states for empty Projects, single
resource sections, workflow detail tabs, candidate lists, queues, or a single
connector's accounts.

## Editing and saving

- Enable `Save` only for valid input differing from the latest confirmed value
  (comparing normalized/trimmed values where submission normalizes them—such as
  chat titles, Project names, and connector account names). Creation forms may
  submit valid defaults; immediate choices apply on change.
- **Concurrent readback:** Replace untouched editors silently with newer
  confirmed server values; when local edits exist, preserve input, cursor,
  selection, and scroll while updating the comparison baseline for `Save` and
  `Discard` (becoming clean silently if equal). Dismiss a pending Discard
  prompt without following the exit request when the draft becomes clean
  or the editor becomes unavailable. `Keep editing` restores editor focus,
  selection, scroll, and keyboard visibility.
- **Validation and submission:** Validate on submit (and optionally on blur
  after an actual edit), focusing the first invalid field while keeping other
  edits. In flight, freeze submission, keep form/scroll/cursor intact, show
  progress in the original action slot, and disable unavailable controls.
  Failure keeps edits and restores `Save` eligibility.
- Use the field's supporting-text slot for single-field errors, or a
  Subheadline (`15`) status row `8` units above actions for multi-field/fieldless
  actions (muted foreground for reconciliation and temporary read/check
  failures, `Error` red for confirmed write or local action failures).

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

| Exception                                                                                                                                                                                                                                                             | Reconciliation contract                                                                                                            |
| --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| [Send in an existing chat](../features/composer.md#send-and-queue)                                                                                                                                                                               | Original message receipt/deduplication or confirmed non-execution.                                                                 |
| [Project creation and Create and move](../features/inbox.md#project-management)                                                                                                                                                                  | Original Project identity to confirm creation without duplicates.                                                                  |
| [First send in a new chat](../features/composer.md#first-send-confirmation)                                                                                                                                                                      | Original chat, message, and optional new Project submission while preserving newer follow-up drafts.                               |
| [Conversation sharing](../features/sharing.md#conversation-sharing)                                                                                                                                                                              | Original share identity, message selection, and visibility scope.                                                                  |
| Codex usage reset ([recovery](../features/conversation.md#failed-replies-and-recovery), [inline card](../features/conversation-cards.md#cloud-browser-authorization-and-usage-resets), [accounts](../features/models.md#subscriptions-and-limits)) | Original idempotency key for the same account so retries consume at most one reset allowance.                                      |
| [Connector authorization](../features/connectors.md#authorization)                                                                                                                                                                               | Original OAuth or device-code attempt and confirmed account receipt.                                                               |
| [Cloud Browser input requests](../features/conversation-cards.md#cloud-browser-input-requests)                                                                                                                                                   | Keep `Check status` while server-reported `Applying` continues.                                                                    |
| [Mail draft send and delete](../features/mail-review.md)                                                                                                                                                                                         | Reconcile with `Check status` while Send/Delete remain locked; confirm Outlook deletes via post-delete readback.                   |
| [For You custom directions](../features/for-you.md#directions-and-send-outcomes)                                                                                                                                                                 | Reconcile original destination/message while locked (under ongoing backoff on Android; single deduplicated attempt on iOS); resend only while identifiers still prevent duplicates. |

Ordinary [conversation action
cards](../features/conversation-cards.md#conversation-action-cards)
use deterministic event IDs for safe user-initiated retry without background
polling or automatic post-failure follow-up retries.

## Floating feedback and Undo

Use one floating feedback card per visible originating pane only for: (1) a
confirmed Undo opportunity, (2) an otherwise invisible result lacking system
feedback, or (3) a transient failure specified by the feature. Confirm in place
first where possible (such as a copy glyph turning into a check), and leave
visible outcomes, drafts, Project expansion, auto-read, and queue delivery
silent.

- **Shared layout and placement:** `20`-unit corners, at least `48` tall,
  `12`-unit leading padding (`2` trailing when a control takes the edge for its
  touch target, else `12`): an optional `16`-unit muted glyph centered on the
  first line (`8` gap), one Subheadline (`15`) Medium message, an optional
  SemiBold foreground action (such as `Undo` or `Retry`), and an optional `16`
  Dismiss `✕` (each meeting the platform minimum touch target), wrapping the
  action onto a second line when accessibility text sizes or narrow widths leave
  the message too little room. Float `8` units above the visible bottom bar or
  composer without changing scroll ranges, keeping the scroll-to-bottom control
  `8` units above the feedback bar.
- **Dismissal and persistence:** A **horizontal swipe in either direction**
  dismisses the card on both Android and iOS (never use a vertical dismissal
  gesture near bottom-edge system gestures); the Dismiss `✕` and screen-reader
  escape also dismiss it. Leaving a pane dismisses its feedback; pending
  operations and actionable errors do not auto-expire.
- **Undo semantics:** Scope Undo to the exact account, workspace, object, and
  operation for
  [eligible list writes](../features/inbox.md#list-writes-and-undo).
  Dismissal, switching away, or timeout preserves the committed action. Tapping
  `Undo` removes the offer, projects the reversal, and runs a separate
  bounded-retry write; on failure, restore confirmed state and show
  `Couldn’t undo the change.` once. Restore keyboard focus to the row or list
  only if focus was inside the feedback card.

### Platform differences (Floating feedback and Undo)

- **Android:**
  - Uses a Material 3 Snackbar host styled as Okou's flat opaque
    `FloatingControl` card (`OnSurface` content, `20dp` corners, no border, no
    shadow, `480dp` max width, `16dp` side inset / `>= 12dp` in narrow hosts).
    Android product UI never uses system Toasts.
  - `5s` default duration extended by the system accessibility timeout (a
    Snackbar with `✕` stays until dismissed).
  - Queues one Snackbar per pane in priority order: confirmed errors first,
    then the newest still-valid Undo (pausing and resuming its remaining
    duration across interrupting errors), then ordinary results. Two-pane peers
    keep their own host; modal takeovers keep one shared host and timer. Does
    not draw an inline spinner.
- **iOS:**
  - Uses a floating Liquid Glass feedback card at `20pt` card radius. Floats
    under the header on For You so it never covers a card's directions.
  - Plain confirmations with no action omit the `✕` button. Supports a mini
    inline spinner in the leading icon slot while retrying.
  - Finished-action feedback expires after `6s` idle while visible, pausing
    during touch interaction, VoiceOver, or backgrounding and restarting after
    presentation handoff or foregrounding.
  - Archiving an open chat returns automatically to the list (with immediate
    Undo reopening the chat and its draft); both Archive and Unarchive Undo
    announce reversal with one plain `"Undone"` confirmation.

## Error copy and formatting

Use Okou's shared English UX writing conventions across all user-facing mobile
error and failure copy unless a feature documents an explicit exception:

| Scenario                               | Standard English pattern                                                                                                           |
| -------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| Single-action failure                  | `Couldn’t <verb>…` (spoken contraction; avoid `Could not …`, `Unable to …`, or passive `could not`)                                |
| Failed save/submit with kept input     | `Couldn’t <verb>[ <object>]. Your <changes / draft / name> is/are kept.` (avoid `still here`, `has been kept`, `is/are preserved`) |
| Unconfirmed save                       | `Couldn’t confirm the change to <setting>.` (or `Couldn’t save <target>.` for a known rejection)                                   |
| Background refresh failure with cache  | `Couldn’t refresh[ <object>]. Showing the last loaded <object>.` in the floating feedback bar                                      |
| Uncached read or load-more failure     | `Couldn’t load[ <object>]` for initial/local read failure; `Couldn’t load more` for paged list tail failure                        |
| No browser available for external link | `Couldn’t open a browser.`                                                                                                         |

- **Punctuation:** End complete sentences (floating feedback bars, field
  supporting text, banners, multi-sentence notices) with a period (`.`). Omit
  trailing periods on centered empty/load-failure titles (`Couldn’t load`,
  `Couldn’t load For you`, `Couldn’t load preview`, `Couldn’t load image`,
  `Couldn’t load PDF`, `Couldn’t open PDF`), tail passive statuses (`Couldn’t
  load more`), inline diagram captions (`Couldn’t render this diagram`), and
  short status badges (`Upload failed`, `Download failed`, `Check failed`,
  `Image unavailable`, `Video unavailable`, `PDF unavailable`, `Source
  unavailable`).
- **Product proper nouns & sentence-case labels:** Always capitalize `Morning
  Brief`, `Suggestions`, and `Personal instructions` (sentence case). Shipped UI
  strings use sentence case for `For you`, `New project`, `Move to project`, and
  `Outside projects`, while specification prose capitalizes `For You` and
  `Project` as surface/object names.
- **Apostrophes:** Use the typographic right single quotation mark `’`
  (`U+2019`) in English UI copy.

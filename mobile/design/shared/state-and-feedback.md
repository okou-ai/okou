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
| On-demand query                                | Interactive search queries ([Workspace search](../features/workspace-search.md), [Find messages](../features/conversation-tools.md#find-messages)) retaining usable results for the same query and reporting partial failures.                                       |
| One operation with bounded retry               | Single-item previews, link/access checks, exports, and mounted [conversation action cards](../features/conversation-cards.md#conversation-action-cards), [Cloud Browser previews](../features/conversation-approvals.md#cloud-browser-session-preview), and [Mail draft review](../features/mail-review.md). |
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
rather than requiring manual reload loops. Manual recovery controls follow
three cross-app rules rather than an ad-hoc button on every screen:

- **Manual `Retry` / `Try again`:** Reserved for user-initiated external
  sessions and restarts that intentionally do not poll in the background (live
  remote desktop/terminal tunnels, system usage, authenticated in-app WebView
  reloads, launch-time unauthenticated session checks, expired provider sign-in
  restarts, and explicit computer setup checks), failed uploads or rejected
  sends, and explicit feature-declared exceptions documented in their owning
  `features/` or `platform/` chapter.
- **Forms:** Reuse `Save` whenever edits remain valid and submittable.
- **Bounded manual status check (`Check status` / `Check original reset`):**
  Used when a feature must reconcile an irreversible, credit-consuming,
  unconfirmed, or server-in-progress write (such as reviewed email sends/deletes,
  server-applying input requests, idempotent usage resets, one-run attachment
  approvals, or unconfirmed Stop). Keep duplicate writes locked while
  reconciling unless the owning feature explicitly allows re-issuing an
  idempotent interrupt (such as `Stop again`).

### Platform differences (Automatic retries)

- **Android:** Bounded retries wait `3s` before each retry (`3` attempts total)
  and replace the default wait with a valid `Retry-After` delay. Standard
  content reads omit manual retry buttons outside the interactive sessions and
  feature-documented exceptions above.
- **iOS:** Bounded read retries wait `1s` then `3s` (`3` attempts total) and
  honor `Retry-After` via `max(delay, Retry-After)` up to `60s` (abandoning the
  foreground attempt if `Retry-After` exceeds `60s`). Failed read surfaces
  offer a quiet `Try again` or `Retry` action on empty/error screens,
  inline load-error rows, and sync-failure feedback, and `Check status` on
  unconfirmed or unavailable interactive cards.

## Content reads

| State                                     | Presentation                                                                                                                                                                                          |
| ----------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| First read, no usable data                | Start on entry. After the platform reveal delay (including retry waits), show a skeleton in the content region—never a bare spinner on an empty page. Keep app bar, Back, and fixed action slots while disabling data-dependent actions. |
| Refresh with usable data                  | Show data immediately. Keep fresh memory-cache and routine chat-list refreshes silent; show progress only where a staleness or query threshold applies, keeping a visible indicator until settled.    |
| Success                                   | Replace in place, record confirmation time, and clear errors. Preserve filter, expansion, and visible scroll anchor. Confirm the whole scope before displaying an empty state.                        |
| Terminal failure, no usable data          | Replace the skeleton with the quiet shared load failure (`Couldn’t load`) inside the same bounds, keeping title, Back, and search/filter intact until the next automatic read, retry, or departure.   |
| Terminal refresh failure with usable data | Stop refresh, preserve content/emptiness/edits, and show one [floating feedback bar](#floating-feedback-and-undo) in the originating pane or panel. Clear on scope change or next success.            |

### Full-screen media skeletons

On Android, the [image](../features/media-viewers.md#image-viewer),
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
- **Shimmer (shared):** Follows the shared skeleton shimmer timing and
  reduced-motion contract in
  [Motion](motion.md#timing-curves-and-reduced-motion).
- **Platform differences (Loading and progress):**
  - **Android:** First-read skeletons reveal after `250ms`. When a page waits
    for several reads, keep the same deadline and visible placeholders until
    the content or a failure takes their place. Keep known search
    and filter controls in place while data loads, disabling unavailable
    actions. Match the first group heading, leading and trailing slots, and
    card action area. Decorative placeholders have no actions. Allow real
    text to wrap and optional rows to appear or disappear. Refresh progress
    overlays a full-width indeterminate Material 3 `LinearProgressIndicator`
    (`4dp` height, `2dp` corners, `Primary` active / `SecondaryContainer`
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

### Sharing edits

If the user loses permission to manage sharing, prevent further edits and
saves. While the current role or audience is unknown, disable `Save` unless
it [rechecks link access](../features/sharing.md#confirmed-links) after an
uncertain save on Android.

When access changes before submission, compare the selection with the latest
confirmed access and update any warning about who will lose access. A
confirmation is valid only for the role, audience and selection the user
reviewed.

- If the selection is still valid and differs from confirmed access, keep it
  and leave `Save` enabled. Require a new tap on `Save` without asking the
  user to choose again.
- If the selection now matches, clear the warning and disable `Save`. Follow
  later access changes until the user edits again.
- If the selection is no longer available, disable `Save` until the user
  makes a valid choice.

## Write results and reconciliation

Apply receipts only to their originating operation. When an ordinary write ends
without confirmation (timeout/disconnect), end the local attempt, revert only
its optimistic projection (or retain the draft as specified), preserve later
edits, report only what is known, and let normal sync converge. When a control
depends on current permissions, stop presenting the stale value as effective
until re-confirmed.

Bounded write retries require a recoverable failure, authorized target,
remaining budget, and either proven non-execution or an explicit
safe-reconciliation contract documented by the owning feature chapter (using a
stable request/resource identity or idempotency key so retries cannot create
duplicate objects, duplicate sends, or double-consume allowances). Where a
write cannot be safely replayed automatically (such as email sends/deletes or
server-applying inputs), lock duplicate writes and reconcile via `Check status`.
Ordinary
[conversation action cards](../features/conversation-cards.md#conversation-action-cards)
use deterministic event identities for safe user-initiated retry without
background polling or automatic post-failure follow-up retries.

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
  - **Clipboard confirmations:** Android 13+ relies on the system clipboard
    overlay instead of duplicating a `Copied` Snackbar; Android 12L and below
    show a brief floating confirmation when no in-place check icon handles it.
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

## Platform compliance and consent gates

Feature chapters link here instead of repeating store-compliance and privacy
gates across surfaces:

- **Android Google Play distribution:** Suppress external billing, plan-upgrade,
  top-up, and Link Wallet purchase links in Play builds (website APK and debug
  builds retain them where applicable).
- **iOS third-party AI data-sharing consent:** Require the user's one-time
  `Share with AI services` consent (configurable under Settings Privacy) before
  sending chat content, For You directions, or continuation replies to AI
  services; if declined, keep the draft or action state intact without sending.

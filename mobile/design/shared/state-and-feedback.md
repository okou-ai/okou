# State and feedback

## Data patterns

Choose one data pattern per operation and scope requests, results, and timers to
the signed-in account, workspace, and target object or query; apply results only
while that scope remains current and authorized.

| Pattern                                        | Criteria and representative surfaces                                                                                                                     |
| ---------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Persistent cache, sync, and optimistic changes | Confirmed content and confirmed empty states that survive restart (chats, Projects, history, resources, preferences, accounts, balances, quotas).        |
| Workspace / catalog memory cache               | [Cached catalog reads](#catalog-memory-cache) for catalogs, analytics, permissions, automations, and secondary panels refreshing silently while valid.   |
| Process-memory cache by event or run           | Derived per-turn metadata (follow-ups, settled Credit usage), refreshed on resync and cleared on access loss.                                            |
| Bundled offline asset in process memory        | Static app-bundled data (Open source licenses), loaded on first entry independent of workspace or network.                                               |
| On-demand query                                | Interactive search (Workspace search, Find messages) retaining usable results for the same query and reporting partial failures.                         |
| One operation with bounded retry               | Single-item previews, link/access checks, exports, mounted action cards, Cloud Browser previews, and Mail draft review.                                  |
| Local view state                               | Filters, expanded Projects, scroll and reading positions (scoped per account/workspace); read markers are server-synced business data.                   |

- **Cache-first display and revocation:** Persist only server-confirmed
  snapshots/events so retries never store guesses. Show matching persisted data
  (including confirmed empty states) immediately once account and workspace are
  known, refreshing on feature triggers. Confirmed access loss or deletion
  clears affected UI/cache, cancels retries, and blocks outdated results from
  reappearing; write rejections on readable resources keep content visible.
  Local storage read/write errors stay silent while keeping in-memory confirmed
  data usable.
- **Disposable media and file caches:** Cached media/attachment bytes are
  disposable and separate from permission-scoped business snapshots; canonical
  server resolution still enforces revisions and revocation (Android keeps
  credential-free disk caches; iOS scopes file caches per workspace—see
  [Android Local Storage](../../../docs/android/android-local-storage.md) and
  [iOS Development](../../../docs/ios/ios-development.md#native-presentation-and-persistence)).
- **Optimistic projections:** Show predictable local edits immediately, keep
  unconfirmed projections and pending sends in memory outside the confirmed
  cache, and persist confirmed results. Appearance, drafts, and draft
  attachments retain local values on sync failure.

## Catalog memory cache

Feature chapters opting into cached catalog reads scope snapshots by account,
workspace, and read range (query, tab, time zone):

- On entry with a fresh cached snapshot, display it immediately and refresh
  silently without stacking duplicate loaders; filter loaded catalogs locally
  (or by query for workspace artifacts).
- If a cached snapshot expires while open, retain visible content; on reentry
  after expiry, treat the load as a cold [first read](#content-reads) (unlike
  persisted chat/history caches, which stay displayable at any age).
- Keep visible content, position, and edits if a refresh fails. Only show
  [floating feedback](#floating-feedback-and-undo) for a refresh when the
  feature documents a required recovery action. Invalidated access clears
  affected cached data immediately.

## Automatic retries

Keep at most one active attempt per operation and scope, retrying only while
valid, recoverable, and safe to replay:

- **Default bounded budget:** `3` attempts total for recoverable read and
  proven-unexecuted-write failures; terminal errors or exhaustion settle the
  attempt.
- **Ongoing foreground backoff:** `3, 3, 6, 12, 24, 48s`, then `48s` repeating
  for realtime connection/channel recovery on both platforms, and on Android for
  chat-list/history sync, safe message resends, and pre-workspace discovery
  (iOS follows the [Inbox recovery rules](../features/inbox.md#reads-and-local-state)
  and uses manual retry for failed sends). Pauses in background and ends on
  success, access loss, scope closure, or exit.
- **Server-requested wait & auth invalidation:** Respect server-directed retry
  delays without expanding the budget. Auth invalidation cancels affected
  attempts/timers and routes to sign-in, access recovery, or reauthorization.

Routine reads recover via automatic business triggers (entry, foreground return,
realtime resync). Manual controls follow three rules:

- **Manual `Retry` / `Try again`:** Reserved for user-initiated external
  sessions/restarts that do not background-poll (live remote desktop/terminal
  tunnels, system usage, authenticated WebView reloads, launch session checks,
  expired provider sign-in restarts, computer setup checks), failed uploads or
  rejected sends, and feature-documented exceptions.
- **Forms:** Reuse `Save` while edits remain valid and submittable.
- **Bounded status check (`Check status` / `Check original reset`):** Used to
  reconcile irreversible, credit-consuming, unconfirmed, or server-applying
  writes (reviewed email sends/deletes, server-applying inputs, usage resets,
  one-run attachment approvals, unconfirmed Stop), keeping duplicate writes
  locked unless the feature permits re-issuing a safe interrupt (`Stop again`).

### Platform differences (Automatic retries)

- **Android:** Bounded retries wait `3s` before each retry (`3` total) and omit
  manual retry buttons on standard reads outside exceptions above.
- **iOS:** Bounded read retries wait `1s` then `3s` (`3` total), abandoning
  foreground retry if a server-requested wait exceeds `60s`. Failed read
  surfaces offer quiet `Try again`/`Retry` actions on empty/error screens
  and inline error rows, plus `Check status` on
  unconfirmed/unavailable interactive cards.

## Content reads

Check each resource independently. A confirmed empty result counts as usable.
Local edits, pending messages, or a different resource on the same screen
cannot establish that a first read succeeded. Repeated failures and exhausted
retries alone never warrant a notice while a confirmed result remains usable.
Keep failures of user actions and their confirmation reads visible.

| State                                     | Presentation                                                                                                                                                                     |
| ----------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| First read, no usable data                | Start on entry; after the platform reveal delay (including retry waits), show a skeleton (never a bare spinner on an empty page). Keep app bar, Back, and fixed slots; disable data-dependent actions. |
| Refresh with usable data                  | Show data immediately; keep fresh cached-catalog and routine chat-list refreshes silent, showing progress only where a staleness or query threshold applies until settled.       |
| Success                                   | Replace in place, record confirmation time, clear errors, and preserve filter, expansion, and scroll anchor. Confirm the whole scope before showing an empty state.              |
| Terminal failure, no usable data          | Replace skeleton with quiet `Couldn’t load` in the same bounds, keeping title, Back, and search/filter intact until the next read, retry, or departure.                          |
| Failed refresh with usable data           | Preserve the confirmed content or empty state, edits and position. Keep background recovery silent across navigation and modal changes.                                          |

A paged resource or artifact list that already has items shows `Couldn’t load
more` (`15`-unit supporting text, `12`-unit gap) at the tail after bounded
failure without shifting existing items.

### Skeleton and progress geometry

- **Shared skeletons & shimmer:** Match resolved surface, insets, and row/card
  heights in Web `skeleton` grey following
  [Motion](motion.md#timing-curves-and-reduced-motion). Android catalogs use
  `44dp` tool tile placeholders (`27%` corners, `12dp` gap) and reserve the
  detail title's scaled line height.
- **Android:** First-read skeletons reveal after `250ms` (multi-read pages keep
  one deadline until content or failure replaces them). See the
  [conversation exception](../features/conversation.md#reading-and-live-history)
  for chat entry. Keep search/filter
  controls in place (unavailable actions disabled), match the first group
  heading, slots, and card action area, and keep placeholders non-interactive.
  Refresh progress overlays a full-width indeterminate Material 3
  `LinearProgressIndicator` (`4dp` tall, `2dp` corners, `Primary` active /
  `SecondaryContainer` track, `>= 3:1`) at the top content edge (below app bar,
  filter strip, or panel title) without consuming height or touches, fading over
  `150ms` (`press`, static at reduced motion) with a read-specific accessible
  label.
- **iOS:** Chat first-load skeletons reveal after `100ms`; list, sheet, and card
  inline reads use a quiet muted spinner + label row, and in-flow problem lines
  use a hairline status banner card. Routine sync stays silent.

### Empty and failure presentation

Center empty and terminal-load-failure states within available content/panel
bounds (`16dp` vertical padding on Android read/empty views; `24`-unit padding
on the shared empty-state layout; `24`-unit bottom padding below the category
strip on headerless search empty states so categories stay aligned):

| Element | Empty                                                                                      | Terminal load failure                                                                                   |
| ------- | ------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------- |
| Mark    | `24`-unit muted glyph (`search` default) on a `52`-unit `state-hover` circle; decorative   | Same mark (Android default `circle-alert`, or surface-specific icon)                                    |
| Text    | `17` Medium primary foreground title, optional `15` muted description (`16` below mark)    | `Couldn’t load` title; never red                                                                        |
| Actions | Up to two compact actions (`16` below text; tonal on Android, outline on iOS)              | Optional `Try again` (`16` below title) only where manual retry applies; omitted on automatic-only reads |
| Width   | Max `300` inside `24` padding                                                              | Same                                                                                                    |

Where space lacks room for the mark, left-align the text alone. Use full empty
states for completed search/Find, tool directories, empty existing chats, wholly
empty resources, and wholly unconnected model accounts; use local text states
for empty Inbox lists or filters below `For you`, empty Projects, single
resource sections, workflow tabs, candidate lists, queues, or one connector's
accounts.

## Editing and saving

- Enable `Save` only for valid input differing from the latest confirmed value
  (comparing normalized/trimmed values where normalized on submit). Creation
  forms may submit valid defaults; immediate choices apply on change.
- **Concurrent readback:** Replace untouched editors silently with newer
  confirmed values; with local edits, preserve input, cursor, selection, and
  scroll while updating the `Save`/`Discard` baseline (becoming clean silently
  if equal). Dismiss a pending Discard prompt without exiting if the draft
  becomes clean or unavailable; `Keep editing` restores focus, selection,
  scroll, and keyboard.
- **Validation and submission:** Validate on submit (and optionally on blur
  after an edit), focusing the first invalid field while keeping other edits.
  While saving, freeze submission, preserve form/scroll/cursor, show progress in
  the original action slot, and disable unavailable controls; failure keeps
  edits and restores `Save`. Place single-field errors in supporting text and
  multi-field/fieldless errors in a `Subheadline` (`15`) status row `8` above
  actions (muted for reconciliation/read/check failures; `Error` red for
  confirmed write or local failures).

## Write results and reconciliation

Apply receipts only to their originating operation. On an unconfirmed ordinary
write (timeout/disconnect), end the attempt, revert only its optimistic
projection (or keep the draft as specified), preserve later edits, report only
what is known, and let sync converge. Stop presenting unconfirmed permission
values as effective until re-confirmed.

Bounded write retries require a recoverable failure, authorized target,
remaining budget, and either proven non-execution or a feature-documented safe
reconciliation contract preventing duplicate objects, duplicate sends, or
double-consumed allowances. Lock duplicate writes and reconcile via
`Check status` when automatic replay is unsafe; ordinary conversation action
cards allow safe user-initiated retry without background polling or automatic
follow-up retries.

## Floating feedback and Undo

Use one floating feedback card per visible originating pane only for: (1) a
confirmed Undo opportunity, (2) an otherwise invisible result lacking system
feedback, or (3) a feature-specified transient failure. Confirm in place first
(such as copy glyph → check) and keep visible outcomes, drafts, Project
expansion, auto-read, and queue delivery silent.

- **Layout & dismissal:** `20`-unit corners, `>= 48` tall, `12` leading padding
  (`2` trailing when a control takes the edge, else `12`), optional `16` muted
  glyph (`8` gap), one `Subheadline` (`15`) Medium message, optional SemiBold
  foreground action (`Undo`/`Retry`), and optional `16` Dismiss `✕` (wrapping
  the action onto a second line when tight). Float `8` above the bottom bar or
  composer without shifting scroll (keeping scroll-to-bottom `8` above it).
  Dismiss via **horizontal swipe in either direction** (never vertical near
  bottom-edge gestures), `✕`, screen-reader escape, or leaving the pane; pending
  operations and actionable errors do not auto-expire.
- **Undo:** Scope to account, workspace, object, and operation for eligible list
  writes. Dismissal, switching away, or timeout keeps the commit. Tapping `Undo`
  projects the reversal and runs a separate bounded-retry write; on failure,
  restore confirmed state and show `Couldn’t undo the change.` once. Restore
  keyboard focus to the row/list only if focus was inside the card.

### Platform differences (Floating feedback and Undo)

- **Android:** Material 3 Snackbar styled as a flat opaque `FloatingControl`
  card (`OnSurface` text/action, no border/shadow, `480dp` max width, `16dp`
  side inset / `>= 12dp` narrow; never system Toasts; no inline spinner).
  Android 13+ relies on the system clipboard overlay instead of a `Copied`
  Snackbar; 12L and below show a brief confirmation when no in-place check
  handles it. `5s` default duration (+ system accessibility timeout; cards with
  `✕` stay until dismissed). Queues one per pane by priority: confirmed errors →
  newest valid Undo (pausing/resuming remaining time across interrupting errors)
  → ordinary results; two-pane peers keep separate hosts, modal takeovers share
  one host/timer.
- **iOS:** Liquid Glass feedback card (`20pt` radius), omitting `✕` on plain
  confirmations and supporting a leading mini spinner while retrying.
  Finished-action feedback expires after `6s` visible idle, pausing during
  touch, VoiceOver, or backgrounding and restarting after handoff or
  foregrounding.

## Error copy and formatting

Use Okou's shared English UX writing conventions across all mobile error/failure
copy unless a feature documents an explicit exception:

| Scenario                               | Standard English pattern                                                                                                           |
| -------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| Single-action failure                  | `Couldn’t <verb>…` (spoken contraction; avoid `Could not …`, `Unable to …`, or passive `could not`)                                |
| Failed save/submit with kept input     | `Couldn’t <verb>[ <object>]. Your <changes / draft / name> is/are kept.` (avoid `still here`, `has been kept`, `is/are preserved`) |
| Unconfirmed save                       | `Couldn’t confirm the change to <setting>.` (or `Couldn’t save <target>.` for a known rejection)                                   |
| Refresh requiring explicit recovery    | `Couldn’t refresh[ <object>]. Showing the last loaded <object>.` where the feature specifies an action                             |
| Uncached read or load-more failure     | `Couldn’t load[ <object>]` for initial/local read failure; `Couldn’t load more` for paged list tail failure                        |
| No browser available for external link | `Couldn’t open a browser.`                                                                                                         |

- **Punctuation & apostrophes:** End complete sentences (floating feedback,
  supporting text, banners, multi-sentence notices) with `.`. Omit trailing
  periods on centered empty/load-failure titles (`Couldn’t load`,
  `Couldn’t load For you`, `Couldn’t load preview`, `Couldn’t load image`,
  `Couldn’t load PDF`, `Couldn’t open PDF`), tail passive statuses (`Couldn’t
  load more`), inline diagram captions (`Couldn’t render this diagram`), and
  short status badges (`Upload failed`, `Download failed`, `Check failed`,
  `File unavailable`, `Image unavailable`, `Video unavailable`, `PDF
  unavailable`, `Source unavailable`). Use the typographic right single
  quotation mark `’` (`U+2019`).
- **Proper nouns & sentence case:** Capitalize `Morning Brief`, `Suggestions`,
  and `Personal instructions`. Shipped UI strings use sentence case for `For
  you`, `New project`, `Move to project`, and `Outside projects`, while spec
  prose capitalizes `For You` and `Project` as surface/object names.

## Platform compliance and consent gates

- **Android Google Play distribution** — Omit app-provided external billing,
  plan upgrade, top-up and Link Wallet purchase actions and links. Keep
  [links in agent replies](../features/conversation-approvals.md#billing-and-link-wallet-handoffs)
  as ordinary links. Website APK and debug builds retain eligible controls.
- **iOS third-party AI data-sharing consent:** Require one-time
  `Share with AI services` consent (Settings Privacy) in the main app before
  sending chat content, voice, For You directions, continuation replies, or
  conversation share links to AI services (the iOS Share Extension prompts per
  attempt); if declined, keep the draft or action state intact without sending.

# Mail review

Single email drafts and enabled mail batches open from conversation links into
the [shared adaptive panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs)
(an action-confirmation flow rather than a full-screen content viewer).

## Conversation card and link routing

Promote a trusted single-draft or enabled batch link in its own top-level
paragraph to a full-width [conversation resource
card](conversation-cards.md#conversation-resource-cards). A single draft uses
the shared summary card layout: a `16dp` `mail` glyph in
`OnSurfaceVariant` (no tile or provider mark) and a trailing `16dp`
`OnSurfaceVariant` chevron; it shows the subject, recipients and status, and
every detail line (recipients, status, `Bounced` included) stays `bodyMedium`
`OnSurfaceVariant`, the review panel carrying status colour. Batches use a 40dp
tile with the shared provider logo or a mail icon for mixed or unavailable
providers (`FieldFill` ground and a corner 27 % of its size, so provider marks
of any shape line up). Pair the
batch title with `Review N drafts` while all members are drafts, then show
delivery progress. Wrap the summary below the title when they no longer fit
together. Keep links inside prose, lists, quotes, and tables inline while
opening the same native review on tap.

- **Batch capability:** While batch review availability is loading, show the
  `250ms` static skeleton on standalone cards and wait before routing tapped
  inline links. Fall back to an ordinary external link when batch review is
  disabled or the batch is confirmed unavailable (without re-checking while
  confirmed). A failed capability check shows a load failure and retries on
  tap, review reopen, or foreground return. Find searches visible transcript
  text (including inline links) and omits standalone action URLs.
- **Recipient & queue summary:** Summarize `To` recipients (or `Cc`/`Bcc` when
  `To` is empty). Show `Queued` when all batch members are queued, or a
  localized queued count (`N queued`) when only some are queued. Unavailable or
  deleted single cards stay visible without an open action or trailing chevron.
- **Refresh:** Refresh mounted mail cards, open reviews, and batch capability
  on foreground return and matching realtime updates while preserving known
  content.

### Gmail read timeouts

As an explicit manual-retry exception to
[Automatic retries](../../../mobile/design/shared/state-and-feedback.md#automatic-retries), when
Gmail times out while reading a single draft:

- Show `Couldn’t load draft` (`OnSurface`) and `Gmail took too long to respond.`
  (`OnSurfaceVariant`) with a compact filled primary `Try again` button (amber
  with an ink label) on both the
  single-draft conversation card and the single-draft review panel. On the card,
  place `Try again` below the clickable card header inside the same card surface
  so opening the review panel and retrying stay separate targets and wrap
  cleanly in narrow or large-text layouts.
- Share in-flight retry state across the card and panel: tapping `Try again`
  shows `Loading email draft…`, disables repeated taps while the retry is in
  flight (retaining keyboard focus), and renders the recovered draft once the
  read succeeds. Tapping a timed-out card opens the review panel in the same
  timeout state rather than silently auto-retrying.
- Keep non-timeout read failures (rate limiting, unavailable or deleted drafts,
  workspace or session failures, and generic read failures) on their existing
  presentation with no manual retry button. An unconfirmed write lock continues
  to take precedence over read-timeout presentation.

## Review panel

Group one draft in inset sections on the grouped ground: a status
row when the draft is more than a draft (`Sent` with a check, `Bounced` in
`Error`, `Queued` muted), then key-value rows for `From` (with the provider),
`To`, `Cc`, `Bcc`, `Subject` and `Status`, omitting empty ones, then the body
under a `Message` heading, then the attachments, and last `Open in Gmail` /
`Open in Outlook` as an external link row. A batch lists its drafts as rows of
one section below the `Select all ready` section.

### iOS

For a single Gmail draft with reviewed sending enabled, open the large sheet.
Show the subject as a heading, group the sender and nonempty recipient lines
above the selectable message, and use the sheet title for the draft status.
Follow the message with the available file names and the Gmail link. Omit the
attachment area for an empty list. Show `Attachment list unavailable.` when
the list is unknown and `File details unavailable` for an unnamed file with
no type.

At accessibility text sizes, stack the review actions to keep both labels
readable. The first `Send` replaces them with `Send this email?`, `Send`
and `Cancel`. Keep the message scrollable. Cancel returns to the same draft.
Closing the sheet or changing the reviewed draft drops the confirmation.

## Reviewed Gmail sends

When reviewed Gmail sending is enabled for the workspace, confirm each selected
draft in order when the selection includes Gmail. Keep the normal Send footer
while submitting. For a Google approval, replace the actions in that same pinned
footer with the message, title and description, plus the sender, recipients and
subject for a batch. Keep the text scrollable. Use the returned labels for a
tonal destructive denial (red label), a primary one-time
approval and a More actions menu only for the persistent scopes Google offers.
Keep the buttons in place and disabled while answering.

A decline leaves the draft editable. A new prompt requires a fresh decision.
Closing the review stops further dispatch. On return within ten minutes, restore
only the remaining selection in the same workspace session and require fresh
confirmation. Uncertain sends stay locked until a status check resolves them.

## Bounce status and delivery failures

When bounce reporting is enabled for the workspace, highlight confirmed
delivery failures on sent emails using `Error`:

- **Single email:** Show `Bounced` on the card and in detail. Keep sent email
  details read-only with provider link when available.
- **Batches:** A single-email bounced batch shows its email count + `Bounced`
  on the card (and `Bounced` on its row in the panel). Multi-email batches show
  the affected email count (e.g., `2 bounced`, counting each email once and
  still including it in sent totals, omitting zero) after sent/queued progress
  on both card and panel. Opening a bounced batch row shows `Bounced` while
  details load and refreshes once if initial details lag behind the batch
  summary.
- **Recipient breakdown:** List failed addresses and localized reasons below
  neutral recipient fields (`bodyMedium` `Error`, `4dp` gaps). Show up to 3
  failures in full; for 4+, show the first 2 plus an expandable remaining-count
  `TextButton` (`Show less` to collapse). When every non-empty `To`/`Cc`/`Bcc`
  recipient bounced, show `All N recipients bounced`, a shared reason only if
  identical, and `Show addresses`.
- **Gate safety:** Only display bounce badges, counts, or failed addresses once
  bounce reporting is confirmed enabled (retaining confirmation across brief
  pauses while mail stays on screen, and re-confirming on fresh visits; keeping
  sent email review usable if the check fails).

## Batch list, filtering, and bulk actions

A batch panel lists unique drafts in stored order with sent/queued/bounced
progress and wrapping `FilterChip` filters (`All`, `Drafts`, `Sent`) carrying
full-batch counts (bounced sent emails appear under `All` and `Sent`).

- **Pagination & rows:** Opening a batch review streams verified email summaries
  progressively across the batch (populating row subjects, recipients, statuses,
  bounce indicators, and selection eligibility without eagerly loading full
  draft bodies or attachments for unopened rows). Paginate filtered lists at up
  to 20 rows per page with `Previous` and `Next` so selection survives page and
  filter changes. Isolate per-row summary failures (`Couldn’t load this draft.`
  in `OnSurfaceVariant`, checkbox disabled, row still clickable to open detail)
  and confirmed unavailable or deleted rows (kept in place under `All` without
  checkbox, activation, or chevron) without blocking other streamed rows.
  Preserve already-delivered rows if the stream fails or ends early, and cancel
  active streams on panel dismissal or lifecycle pause. Empty states: `No drafts
left` when `Drafts` has no remaining unsent items, `No matching emails`
  otherwise. Two-line batch and attachment rows use `>= 72dp` height, `12dp`
  corners, `ListItem` padding, `12dp` gaps, `bodyLarge` title, `bodyMedium`
  `OnSurfaceVariant` subtitle, and `24dp` end chevron.
- **Selection:** Show an independent leading Material 3 checkbox on idle ready
  drafts (`Draft` status, verified summary loaded, healthy account, no
  unconfirmed write, `>= 1` recipient) while keeping the row clickable to open
  detail. Omit checkboxes on `Sent`, `Deleted`, and `Unavailable` rows; disable
  on loading, failed-summary, queued, sending, reconnect-required, recipientless,
  or unconfirmed rows and during active bulk actions. Show a `Select all ready`
  tri-state checkbox row when `Drafts` is non-empty outside the `Sent` filter.
  Automatically deselect any draft that stops being ready.
- **Pinned batch footer:** Visible whenever drafts remain, a bulk action is
  running, a bulk outcome notice is shown, or a capability check failed. Places
  a tonal destructive `Discard` (red label)
  before filled `Send` / `Send N` (enabled when `>= 1` ready draft is selected
  and idle).
- **Bulk Send:** Confirms in the [shared confirmation
  dialog](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs)
  previewing up to 3 emails + remaining count
  (`Each email will be sent separately.` for multiple drafts). Re-verifies
  batch-send availability before submitting (closing without sending if
  disabled, showing a temporary notice if the check fails). Announces partial
  outcomes politely (`sent`, `queued`, `already deleted`, `failed`,
  `couldn’t be confirmed`, `not sent`, `skipped`, rate-limit guidance), keeping
  failed/rate-limited/not-started drafts selected for retry while deselecting
  resolved or unconfirmed ones without triggering reload storms.
- **Bulk Discard:** Confirms destructively (noting sent emails are unaffected),
  deletes selected drafts sequentially with live progress (preserving Outlook
  post-delete verification), and stops early on provider rate limits or
  auth/session failures. Per-row outcomes: `Failed` (`Error`), `Outcome
unknown`, `Rate limited`, `No recipients` (`OnSurfaceVariant`).

## Single draft review, attachments, and writes

Opening a batch member uses the
[compact horizontal panel transition](../../../mobile/design/shared/motion.md#adaptive-panel-transitions)
and lazily loads full draft details (body, inline images, attachments, provider
links, and single-draft write actions) while keeping the known summary status
visible; Back returns to the batch at the same scroll position and row focus
(scrim tap, sheet drag, or Escape dismisses directly to the conversation).

- **Content & quoting:** Display provider, From, recipients, subject, body, and
  attachments (`bodySmall` `OnSurfaceVariant` labels above wrapping `bodyMedium`
  values; `Sent email` heading for sent messages). Render selectable HTML body
  natively (visible links, numbered/bulleted lists, quotes, table cell
  separators and row breaks; omitting non-body markup and keeping remote images
  inert). On non-deleted drafts and sent emails, place `Quote` (without `Fork`)
  in Android's native text-selection menu immediately after `Copy`—ahead of
  `Select all` and third-party text-processing actions—closing review into the
  focused composer note with mail quote metadata. Open HTTP(S) links via
  [External links](../../../mobile/design/shared/layout-and-navigation.md#external-links) (routing
  first-party Okou web URLs to the authenticated WebView when supported),
  `mailto:` in email, `tel:` in dialer (keeping embedded-credential or
  other-scheme links plain text). Give failed launches
  [error priority](../../../mobile/design/shared/state-and-feedback.md#floating-feedback-and-undo) in the
  panel Snackbar.
- **Inline CID images & attachments:** Load authenticated inline draft images
  up to `280dp` tall (`250ms` static skeleton `Loading image…`, styled
  `Image unavailable` on failure), caching Outlook inline parts while unchanged
  and reloading Gmail inline images/previews whenever Gmail replaces the draft
  message. Open previewable attachments (images, PDFs, video, audio, and
  UTF-8 text/Markdown/JSON/CSV/TSV/log files up to `256 KiB`) in the full-screen
  local viewer above the modal ([Image details](media-viewers.md#image-viewer)
  for images, `Open with`, `Share file`/`Share image`, and
  `Save file`/`Save image` once ready); keep unpreviewable or oversized files in
  the adaptive panel (`Save` and `Open with`, reserving `Preview unavailable`
  for unreadable files). Offer
  `Open in Gmail` / `Open in Outlook` via
  [External links](../../../mobile/design/shared/layout-and-navigation.md#external-links) when
  available. Cancel pending downloads when leaving.
- **Reconnect:** When the provider account requires reconnection, open the
  connector reconnect panel exclusively (keeping verification alive if
  navigating away) and refresh the draft on verified success.
- **Send, Delete, and status checks:** Pinned footer places a tonal destructive
  `Delete` (red label) before filled `Send` (`8dp` gaps). Re-read the draft
  before writing and show any changed content (including replaced Gmail drafts)
  for review before proceeding. Delete requires confirmation; Outlook deletes
  verify by reading back the original draft before showing deleted. Show
  `Sending…` / `Deleting…` from preflight through resolution, locking both
  writes while in progress, queued, or unconfirmed.
  - `Queued` drafts display `Queued to send shortly. Status updates
automatically once sent.` with `Check status` (restoring writes if the
    draft returns to `Draft`).
  - Uncertain send/delete outcomes keep the panel open with `Check status` and
    announce e.g. `Couldn’t confirm whether this draft was deleted. Check status
before taking further action.`.
  - Use `OnSurfaceVariant` for pending, unconfirmed, read-failure, rate-limit,
    and temporary send rejection notices (preserving the draft and waiting for
    explicit action or fresh invalidation before re-reading); use `Error` for
    confirmed write failures needing attention and for `Bounced` / `Failed`
    deliveries in the panel. A `Sent` detail notice uses `success` green and a
    `Reconnect` status stays `OnSurfaceVariant`.
  - An unavailable inline image uses the neutral `FieldFill` ground at the small
    `8dp` shape.

## Verification

- On iOS, check short and long Gmail drafts with large text, known empty,
  named and missing attachment details. Verify that canceling leaves the
  draft unsent and that sending requires a fresh confirmation.
- Verify standalone and inline batch routing across enabled, disabled, failed,
  and unavailable states, plus queued/bounced card and panel summaries.
- Verify that a timed-out draft opens from the entire header while `Try again`
  retries independently. Check shared in-flight loading state, duplicate-tap
  prevention, recovery to the fully rounded target and no retry button on
  non-timeout errors.
- Verify progressive batch summary streaming without eager full-draft loads for
  unopened rows, lazy detail load on row open with Back return, isolated row
  failures/unavailability, and clean stream cancellation on pause or dismissal.
- Verify bounce recipient expansion (`All N recipients bounced` vs. partial
  lists), batch filtering/pagination/selection persistence, bulk Send partial
  outcomes, and sequential bulk Discard (including Outlook post-delete checks).
- Verify amber only on `Send`, `Try again` and the one-time Google approval:
  tonal red `Delete` / `Discard` / denial, muted card details and `Reconnect`,
  green `Sent` in the panel, the `16dp` card glyph and chevron, and the neutral
  logo tile, in light and dark themes.
- Verify draft content rendering, selection `Quote`, CID image reload on Gmail
  draft replacement, full-screen vs. panel attachment preview, `Check status`
  reconciliation, and `320dp` / `200%` wrapping in light and dark themes.

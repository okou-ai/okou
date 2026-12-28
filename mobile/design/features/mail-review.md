# Mail review

Single email drafts and enabled mail batches open from conversation links into
an action-confirmation review surface—the
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
on Android and the shared approval sheet on iOS—rather than a full-screen
content viewer.

## Conversation card and link routing

Both Android and iOS promote trusted single-draft and batch links to full-width
[conversation resource cards](conversation-cards.md#conversation-resource-cards)
(Android promotes standalone top-level paragraph links after checking batch
capability; iOS promotes both standalone and inline prose links outside code
spans, code blocks, and tables without a client batch-capability gate):

- **Single draft card:** Uses the shared summary card layout with a `16`-unit
  `mail` glyph in `OnSurfaceVariant` (no tile or provider mark) and a trailing
  `16`-unit `OnSurfaceVariant` chevron, showing subject, recipients, and status
  in `bodyMedium` `OnSurfaceVariant` while the review panel/sheet carries status
  color.
- **Batch card:** Uses a `40`-unit neutral tile (`FieldFill` / `state-hover`
  ground, `27%` corner radius) holding the shared provider logo or a `mail`
  glyph for mixed or unavailable providers. Pairs the batch title with
  `Review N drafts` (`Review 1 draft`) while all members are drafts, then shows
  delivery progress, wrapping the summary below the title when they no longer
  fit side by side.
- **Recipient & queue summary:** Android single/batch summaries and iOS batch
  rows summarize `To` recipients (falling back to `Cc`/`Bcc` when `To` is
  empty), while iOS single-draft cards format `To:` plus nonempty `Cc:` joined
  by ` · ` without `Bcc` fallback. When batch members are queued, Android shows
  `Queued to send` when all members are queued (or `N queued` when only some
  are queued), while iOS always shows `N queued` on batch cards and summaries.
- **Refresh:** Refreshes mounted mail cards, open reviews, and batch capability
  on foreground return and matching realtime updates while preserving known
  content.

### Platform differences (Conversation card and link routing)

- **Android:**
  - Keeps mail links inside prose, lists, quotes, and tables inline while
    opening the same native review on tap.
  - **Batch capability:** While batch review availability is loading, shows the
    `250ms` skeleton on standalone cards and waits before routing tapped
    inline links. Falls back to an ordinary external link when batch review is
    disabled or the batch is confirmed unavailable (without re-checking while
    confirmed). A failed capability check shows a load failure and retries on
    tap, review reopen, or foreground return. Find searches visible transcript
    text (including inline links) and omits standalone action URLs.
  - Shows batch delivery progress as `X of Y sent` (plus `N queued` and
    `N bounced` when confirmed enabled). Unavailable or deleted single cards
    stay visible without an open action or trailing chevron.
- **iOS:**
  - Promotes both standalone and inline prose single-draft and batch links
    (outside code spans, code blocks, and tables, splitting surrounding prose
    around the card and without a client batch-capability gate) into native
    cards (`Loading email draft…` / `Loading emails…` while fetching;
    `View details to try again` or `Tap to try again` on load failure;
    `Email draft unavailable` / `Email batch unavailable` when absent).
  - Shows batch delivery progress as `N sent · M not sent` (joined with
    `K queued` and `B bounced` when non-zero, prefixed with `N emails` if
    total members exceed those states).

### Gmail read timeouts

As an explicit manual-retry exception to
[Automatic retries](../shared/state-and-feedback.md#automatic-retries), when
Gmail times out while reading a single draft:

- Show `Couldn’t load draft` (`OnSurface`) and `Gmail took too long to respond.`
  (`OnSurfaceVariant`) with a compact filled primary `Try again` button (amber
  with an ink label) on both the single-draft conversation card and the
  single-draft review panel/sheet. On Android, place `Try again` below the
  clickable card header inside the same card surface so opening the review panel
  and retrying stay separate targets and wrap cleanly in narrow or large-text
  layouts (on iOS, `Try again` sits beside the clickable card header inside the
  same card row).
- Share in-flight retry state across the card and review: tapping `Try again`
  shows `Loading email draft…`, disables repeated taps while the retry is in
  flight (retaining keyboard focus on Android), and renders the recovered draft
  once the read succeeds. Tapping a timed-out card opens the review in the same
  timeout state rather than silently auto-retrying.
- On Android, keep non-timeout read failures (rate limiting, unavailable or
  deleted drafts, workspace or session failures, and generic read failures) on
  their existing presentation with no manual retry button. On iOS, omit the
  inline card `Try again` button (`View details to try again`) and keep the
  quiet `Try again` load-error row inside the review sheet (omitting retry when
  a draft is unavailable or deleted). On Android, an unconfirmed write lock
  continues to take precedence over read-timeout presentation; on iOS, write
  actions stay locked until readback confirms status, while a read-timeout
  refresh renders `Couldn’t load draft` with read-only `Try again` on the card
  (and beneath the attempt error inside the review sheet).

## Review panel

On Android, group one draft in inset sections on the grouped ground: a status
row when the draft is more than a draft (`Sent` with a check, `Bounced` in
`Error`, `Queued to send` muted), then key-value rows for `From` (with the provider),
`To`, `Cc`, `Bcc`, `Subject`, and `Status`, omitting empty ones, then the body
under a `Message` heading, then the attachments, and last `Open in Gmail` /
`Open in Outlook` as an external link row. A batch lists its drafts as rows of
one section below the `Select all ready` section.

### iOS

For a single Gmail draft with reviewed sending enabled, open a full-height
sheet titled `Draft` (or `Email` once sent). Show the subject as a
heading, group the sender (`From:`) and nonempty recipient lines (`To:`, `Cc:`,
`Bcc:`) above the selectable plain-text message, and follow the message with the
available attachment filenames and `Open in Gmail`. Omit the attachment area for
an empty list. Show `Attachment list unavailable.` when the list is unknown and
`File details unavailable` for an unnamed file with no type. At accessibility
text sizes, stack the `Move to Trash` and `Send` actions to keep both labels
readable. The first `Send` replaces them inline with `Send this email?`, `Send`,
and `Cancel`. Keep the message scrollable. `Cancel` returns to the same draft.
Closing the sheet or changing the reviewed draft drops the confirmation.

For ordinary (non-reviewed or Outlook) single drafts, iOS opens a medium-to-large
sheet titled `Email` with grouped `To`, `Cc` (when nonempty), `Subject`,
`Status`, a non-clickable `Attachments` count row (`1 file` / `N files`) when
present, a selectable `Message` section, and `Open in Gmail` / `Open in Outlook`.
Tapping `Send` or `Discard` confirms via a system confirmation dialog
(`Send this email?` / `Discard this draft?`). If reconnection is required, a
static section footer states
`"Reconnect your mail account on the web to send this draft."`.

## Reviewed Gmail sends

When reviewed Gmail sending is enabled for the workspace, both Android and iOS
confirm each selected draft sequentially when the selection includes Gmail. Keep
the normal Send footer while submitting. When Google returns an approval prompt
(such as `Allow Okou to send this email via Gmail?`), replace the actions in
that same pinned footer with the returned message, title, and description—plus
the sender, recipients, and subject for a batch—keeping the text scrollable.
Expose the returned labels (`Don't allow`, `Allow once`, and any persistent
`Always allow…` scopes offered by Google inside `More actions`). Keep buttons in
place and disabled while answering. When Google requires read approval before
showing a draft, expose `Review access` in the footer (or inside an expanded
batch row on iOS).

A decline leaves the draft editable. A new prompt requires a fresh decision.
Closing the review stops further dispatch. On return within ten minutes, restore
only the remaining selection in the same workspace session and require fresh
confirmation. Uncertain sends stay locked until a status check resolves them.

### Platform differences (Reviewed Gmail sends)

- **Android:** Renders the denial action (`Don't allow`) as a tonal destructive
  button (red label), the one-time approval (`Allow once`) as a filled primary
  button, and persistent scopes inside a text-labeled `More actions` menu
  button. If a refresh is running when the user taps `Review access`, wait
  for the latest details. Open the prompt only if the message is unchanged.
  A new revision requires a fresh tap. Also wait for any overlapping refresh
  before submitting a choice or displaying the approved message.
  A matching refresh preserves access even for an already sent message.
  After `Allow once`, a delayed request for header access from the same batch
  cannot hide the approved message or remove its recipients after Back.
  A later refresh still checks access again.
- **iOS:** Renders the denial action (`Don't allow`) as a neutral outline
  capsule button, the one-time approval (`Allow once`) as a filled primary
  capsule button, and persistent scopes inside an outline `chevron-down` icon
  menu button (accessible label `More actions`), capping the scrollable prompt
  text at `160pt` height and stacking actions vertically when width is tight.
  If a reviewed send fails, show the server's reason once as
  [temporary feedback](../shared/state-and-feedback.md#floating-feedback-and-undo)
  above the actions in the open single or batch sheet. The refreshed draft
  shows its current status. The batch summary still counts the original attempt.

## Bounce status and delivery failures

Both Android and iOS highlight confirmed delivery failures on sent emails using
destructive `Error` styling and show `Bounced` / `N bounced` indicators on
affected single emails and batches.

### Platform differences (Bounce status and delivery failures)

- **Android:**
  - **Single email:** Show `Bounced` on the card and in detail. Keep sent email
    details read-only with provider link when available.
  - **Batches:** A single-email bounced batch shows its email count + `Bounced`
    on the card (and `Bounced` on its row in the panel). Multi-email batches
    show the affected email count (e.g., `2 bounced`, counting each email once
    and still including it in sent totals, omitting zero) after sent/queued
    progress on both card and panel. Opening a bounced batch row shows `Bounced`
    while details load and refreshes once if initial details lag behind the
    batch summary.
  - **Recipient breakdown:** List failed addresses and localized reasons below
    neutral recipient fields (`bodyMedium` `Error`, `4dp` gaps). Show up to 3
    failures in full; for 4+, show the first 2 plus an expandable
    remaining-count `TextButton` (`Show less` to collapse). When every non-empty
    `To`/`Cc`/`Bcc` recipient bounced, show `All N recipients bounced`, a shared
    reason only if identical, and `Show addresses`.
  - **Gate safety:** Only display bounce badges, counts, or failed addresses
    once bounce reporting is confirmed enabled (retaining confirmation across
    brief pauses while mail stays on screen, and re-confirming on fresh visits;
    keeping sent email review usable if the check fails).
- **iOS:**
  - Displays bounce status directly whenever bounce metadata is returned on the
    draft or batch summary (no separate client bounce-reporting gate check).
  - Highlights bounced batch rows in destructive red and renders a compact
    destructive status row inside single-draft and expanded batch details:
    `Bounced for <recipients>` for one bounced recipient, or
    `Bounced for N recipients: <recipients>` for multiple recipients. Per-reason
    explanations and `Show addresses` expansion are currently Android-only.

## Batch list, filtering, and bulk actions

On both Android and iOS, opening a batch review streams verified email summaries
progressively across the batch—populating row subjects, recipients, statuses,
bounce indicators, and selection eligibility without eagerly loading full draft
bodies or attachments for unopened rows—and preserves selection eligibility only
for idle ready drafts (`Draft` status, verified summary loaded, healthy account,
no unconfirmed write, `>= 1` recipient), automatically deselecting any draft
that stops being ready.

### Platform differences (Batch list, filtering, and bulk actions)

- **Android:**
  - **Filtering & pagination:** Lists unique drafts in stored order with
    sent/queued/bounced progress and wrapping `FilterChip` filters (`All N`,
    `Drafts N`, `Sent N`) carrying full-batch counts (bounced sent emails appear
    under `All` and `Sent`). Paginates filtered lists at up to 20 rows per page
    (`Page X of Y` with `Previous` and `Next`) so selection survives page and
    filter changes. Isolates per-row summary failures (`Couldn’t load this
    draft.` in `OnSurfaceVariant`, checkbox disabled, row still clickable to
    open detail) and confirmed unavailable or deleted rows (kept in place under
    `All` without checkbox, activation, or chevron) without blocking other
    streamed rows. A successful detail read restores the summary and eligible
    actions for a failed row. Preserves already-delivered rows if the stream
    fails or ends early, and cancels active streams on panel dismissal or
    lifecycle pause.
    Empty states: `No drafts left` when `Drafts` has no remaining unsent items,
    `No matching emails` otherwise. Batch and attachment rows use the shared
    [inset grouped rows](../shared/components.md#list-rows-and-segmented-lists)
    (`bodyLarge` title, `bodySmall` `OnSurfaceVariant` subtitle, and `16dp`
    trailing chevron inside inset grouped cards).
  - **Selection & child detail:** Shows an independent leading Material 3
    checkbox on idle ready drafts while keeping the row clickable to push into
    child detail. Omits checkboxes on `Sent`, `Deleted`, and `Unavailable` rows;
    disables on loading, failed-summary, queued, sending, reconnect-required,
    recipientless, or unconfirmed rows and during active bulk actions. Shows a
    `Select all ready` tri-state checkbox row when `Drafts` is non-empty outside
    the `Sent` filter. Ignore a delayed checkbox or Select all tap if any
    draft it would select is no longer ready. Recovery requires a fresh tap.
    If a streamed summary conflicts with details just loaded during the same
    review, keep the verified subject in the row, even after Back. While
    rechecking, show queued or sending progress if reported, otherwise show
    `Loading email draft…`. Clear the row's selection and any affected
    confirmation. Keep an open detail visible and disable Send, Discard,
    Move to Trash and Review access until the check finishes. A conflicting
    summary or a change in send status closes a pending Gmail read approval.
    A late response cannot make the draft selectable again. This also
    applies to a Gmail retry started before returning to the list, even
    when a new summary has already dismissed a bulk confirmation.
    Refreshing an unchanged message keeps its approval open. If another update arrives
    for that draft or account, wait for the latest details
    before enabling the row. Other rows remain usable. A new confirmation
    uses the refreshed recipients and subject. If the check fails, keep the
    row unselectable until a successful refresh. A missing draft or loss of
    access clears its content. Once detail confirms that a message is queued,
    sending, sent or deleted, an older summary cannot replace its subject.
    If a send returns to `Draft`, keep the row disabled until a fresh summary
    or detail confirms the recipients and account access. A status change
    alone cannot restore selection. Unopened rows use the summary stream.
  - **Pinned batch footer:** Visible whenever drafts remain, a bulk action is
    running, a bulk outcome notice is shown, or a capability check failed.
    Places a tonal destructive `Discard` (red label) before filled `Send` /
    `Send N` (enabled when `>= 1` ready draft is selected and idle). Both
    actions use the ready selection in batch order across pages and filters.
    If a tap arrives after that selection or its reviewed content changes,
    ignore the tap. A confirmation applies only to the dialog the user saw.
    If a selected draft's summary changes before confirmation, close the
    dialog and keep eligible drafts selected. Restoring the original summary
    still requires opening a new dialog.
    From confirmation through the Gmail policy check and each write, keep
    Send and Discard disabled for that draft in detail and other batches.
    Release the drafts if the check fails or the review closes during the
    check. A conflicting summary during the policy check skips that draft
    and requires a fresh selection. Recheck each draft before writing. Skip
    a queued draft if a refresh changes its reviewed content or reports it
    missing before dispatch. Even if a later refresh restores the original
    content, the user must confirm the draft again.
    If a read loses access during review or a write, hide the draft details
    and summary and clear its selection. A late receipt still counts toward
    the result but cannot restore the email content. If access is lost during
    Outlook deletion verification, wait for a fresh status check. A session
    or authorization failure stops further submissions in the batch and
    closes pending approvals. A missing draft affects only that draft.
    Keep any action already started on another device pending until its
    outcome is confirmed.
    For both actions, count each draft once. Include confirmations received
    while later drafts are in progress. If another device completes Gmail
    approval, count the result even when a card or detail refresh arrives
    before the approval response. Close the stale prompt without submitting
    again. Gmail can show a temporary sending status during a local request.
    If the user declines and the draft returns to an editable state, allow
    a fresh confirmation. Distinguish an interrupted request with an unknown
    outcome from a draft that never started. An individual retry does not
    change the result of the earlier batch attempt.
  - **Bulk Send:** Confirms in the
    [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
    previewing up to 3 emails + remaining count
    (`Each email will be sent separately.` for multiple drafts). When a row
    loses its selection during refresh, close any pending Send or Discard
    dialog that includes it. If the batch lists the row as unavailable, keep
    only a disabled notice while awaiting review. Clear the email content
    and replace the Send preview with `Email draft unavailable`. Close the
    notice when review confirms the loss, detail access is denied, or the
    row becomes available again. Recovery leaves the row unselected and
    preserves other selections. Re-verifies
    batch-send availability before submitting (closing without sending if
    disabled, showing a temporary notice if the check fails). Announces partial
    outcomes politely (`sent`, `queued`, `already deleted`, `failed`,
    `couldn’t be confirmed`, `not sent`, `skipped`, rate-limit guidance),
    keeping failed/rate-limited/not-started drafts selected for retry while
    deselecting resolved or unconfirmed ones without triggering reload storms.
    When a detail, batch card or review stream confirms a send, the row and
    batch counts keep that result even if the response is lost or still shows
    the send in progress. A confirmed send supersedes an earlier queue receipt.
  - **Bulk Discard:** Confirms destructively (`Discard N drafts?` / `Move to
    Trash` noting sent emails are unaffected), deletes selected drafts
    sequentially with live progress (`Discarding X of Y…`, preserving Outlook
    post-delete verification), and stops early on provider rate limits or
    auth/session failures. Queued drafts still open on demand. Keep confirmed
    Gmail deletions even if the response is lost. Outlook can roll back a
    deletion, so a read during the request cannot confirm it. After acknowledgment, a fresh
    check that finds the draft still exists allows retry in detail and all
    available rows unless Outlook requires reconnection. If the response is
    lost, seeing the draft still present does not enable retry. A row reported
    missing by its batch stays disabled until that batch confirms access. A
    successful detail refresh restores rows disabled by a denied detail read.
    Recovery requires selecting the draft again. After an early stop, eligible
    drafts that never started can be retried. Per-row
    outcomes: `Failed` (`Error`),
    `Outcome unknown`, `Rate limited`, `No recipients` (`OnSurfaceVariant`).
- **iOS:**
  - **Segmented controls & inline expansion:** Presents a full-height approval
    sheet with a segmented control (`All`, `Draft`, `Sent` without counts), a
    `Select all ready` toggle, and an `Expand all` / `Collapse all` button.
    Loads rows via infinite scroll in increments of 20 rather than numbered
    pages. Each row uses a selection toggle plus an expandable `Email details`
    disclosure that lazily loads full draft content on expansion and renders
    per-row `Discard` (or `Move to Trash`) and `Send` actions inside the
    expanded section.
  - **Pinned Send-only footer:** Offers a single filled primary Send button
    (`Send all (N)` when all ready drafts are selected, or `Send selected (N)`)
    below a footnote outcome summary (`N sent · M queued · K failed · P check
    status · Q not sent · R skipped`). Bulk Send confirms in a system
    confirmation dialog (`Send this email?` / `Send N emails?`) with
    `"Each recipient gets their own email."` and up to 3 recipients (`+N`). Bulk
    Discard is currently Android-only (iOS discards individual drafts inside
    expanded rows).
  - **Shipped copy differences:** Row summary failures display
    `"Could not load email draft."` with retry (vs. Android's
    `"Couldn’t load this draft."`), unavailable rows show
    `"Email draft unavailable. It was sent or deleted elsewhere."`, and
    unconfirmed status recovery reads `"Check draft status"` (vs. Android's
    `"Check status"`).

## Single draft review, attachments, and writes

### Platform differences (Single draft review, attachments, and writes)

- **Android:**
  - Opening a batch member uses the
    [compact horizontal panel transition](../shared/motion.md#adaptive-panel-transitions)
    and lazily loads full draft details (body, inline images, attachments,
    provider links, and single-draft write actions) while keeping the known
    summary status visible; Back returns to the batch at the same scroll
    position and row focus (scrim tap, sheet drag, or Escape dismisses directly
    to the conversation).
  - **Content & quoting:** Display provider, From, recipients, subject, body,
    and attachments (`bodySmall` `OnSurfaceVariant` labels above wrapping
    `bodyMedium` values; `Sent email` heading for sent messages). Render
    selectable HTML body natively (visible links, numbered/bulleted lists,
    quotes, table cell separators and row breaks; omitting non-body markup and
    keeping remote images inert). On non-deleted drafts and sent emails, place
    `Quote` (without `Fork`) in Android's native text-selection menu immediately
    after `Copy`—ahead of `Select all` and third-party text-processing
    actions—closing review into the focused composer note with mail quote
    metadata. Open HTTP(S) links via
    [External links](../shared/layout-and-navigation.md#external-links)
    (routing first-party Okou web URLs to the authenticated WebView when
    supported), `mailto:` in email, `tel:` in dialer (keeping
    embedded-credential or other-scheme links plain text). Give failed launches
    [error priority](../shared/state-and-feedback.md#floating-feedback-and-undo)
    in the panel Snackbar.
  - **Inline CID images:** Load authenticated inline draft images
    up to `280dp` tall (`250ms` skeleton `Loading image…`, styled
    `Image unavailable` on neutral `FieldFill` at `8dp` corners on failure).
    Keep the failure message outside the body selection so users can copy or
    quote the text on both sides of an image without including the message.
    Cache unchanged Outlook inline parts and reload Gmail inline images and
    previews whenever Gmail replaces the draft message.
  - **Attachments:** Offer `Open in Gmail` / `Open in Outlook` via
    [External links](../shared/layout-and-navigation.md#external-links) when
    available. Cancel pending downloads when leaving.
    - If the reported size exceeds `512 MiB`, keep the attachment in the
      adaptive panel and show `File exceeds 512 MiB`. Skip the download and
      omit `Save` and `Open with`.
    - Open supported attachments in the full-screen local viewer above the
      panel as they download. Use the shared viewers for
      [images](media-viewers.md#image-viewer) (including `Image details`),
      [PDFs](media-viewers.md#pdf-viewer), and
      [video and audio](media-viewers.md#video-and-audio-playback).
      Apply the individual preview limits for
      [text and code](document-viewers.md#structured-text-code-and-configuration-documents),
      [archives](document-viewers.md#archives), and
      [SQLite databases](document-viewers.md#sqlite-databases).
      For example, a downloadable `300 KiB` UTF-8 log opens full screen with
      the first `256 KiB` and a truncation notice.
    - Once the file is ready, the full-screen viewer’s available actions
      (`Save file`, `Share file`, and `Open with`) use the complete original
      even when the preview is truncated. Images use `Save image` and
      `Share image`.
    - Keep unsupported formats in the adaptive panel. After a successful
      download, show `No preview is available for this file` with `Save` and
      `Open with`. If the file is unavailable, show `Preview unavailable`
      without either action.
    - In either preview, if the system file picker stays open while Android
      recreates the preview, wait for the same attachment to reload and save
      it once to the chosen destination. Stop if the user cancels or leaves,
      the download fails, access is lost, or the draft, attachment, message,
      or downloaded content changes.
  - **Reconnect:** When the provider account requires reconnection, open the
    connector reconnect panel exclusively (keeping verification alive if
    navigating away) and refresh the draft on verified success.
  - **Send, Discard / Move to Trash, and status checks:** Pinned footer places a
    tonal destructive `Discard` (for ordinary drafts) or `Move to Trash` (for
    reviewed Gmail drafts) in red label before filled `Send` (`8dp` gaps), or
    `Review access` when Google read approval is required before displaying the
    draft. Re-read the draft before writing and show any changed content
    (including replaced Gmail drafts) for review before proceeding. Discarding
    requires confirmation (`Discard this draft?` for ordinary drafts; Google
    approval for reviewed Gmail drafts); Outlook deletes verify by reading back
    the original draft before showing `Discarded`. If a refresh reports changed
    content, lost access or a draft that is no longer editable, stop any
    pending confirmation, including a Gmail approval that arrives later.
    Already submitted writes still need a result. Losing read access closes
    the discard dialog and attachment preview. Ignore delayed taps on the
    unavailable draft. An old dialog cannot confirm or dismiss a new one,
    even if the same draft becomes readable again. Show `Sending…`,
    `Discarding…`, or `Deleting…` from preflight through resolution, locking
    both writes while in progress, queued, or unconfirmed.
    - `Queued` drafts display `Queued to send shortly. Status updates
      automatically once sent.` with `Check status` (restoring writes if the
      draft returns to `Draft`).
    - Uncertain send/delete outcomes keep the panel open with `Check status` and
      announce e.g. `Couldn’t confirm whether this draft was deleted. Check
      status before taking further action.`.
    - Use `OnSurfaceVariant` for pending, unconfirmed, read-failure, rate-limit,
      and temporary send rejection notices (preserving the draft and waiting for
      explicit action or fresh invalidation before re-reading); use `Error` for
      confirmed write failures needing attention and for `Bounced` / `Failed`
      deliveries in the panel. A `Sent` detail notice uses `Success` green and a
      `Reconnect` status stays `OnSurfaceVariant`.
- **iOS:**
  - Displays plain selectable text bodies without HTML formatting, inline CID
    images, or text-selection `Quote`.
  - Shows non-clickable attachment summaries (`1 file` / `N files` on plain
    drafts; filenames, `Attachment list unavailable.`, `File details
    unavailable`, or `Open Gmail to check or download attachments.` on Gmail
    drafts) and `Open in Gmail` / `Open in Outlook` external link rows.
  - Reconnect displays static guidance
    `"Reconnect your mail account on the web to send this draft."` rather than
    an in-app connector reconnect panel.
  - Queued drafts show a muted `Queued to send` status row (without the extended
    `Queued to send shortly…` detail banner), and uncertain write recovery uses
    `Check draft status`. Single-draft actions use `Discard` or `Move to Trash`
    paired with `Send`, or `Review access` when read approval is required.

## Verification

- On iOS, verify that a rejected Gmail send shows the reason and that reopening
  the sheet does not repeat it. If a status check finds `Sent`, show `Sent`
  without a lingering error. An unresolved send keeps `Check draft status`.
- Verify Gmail read-timeout manual retry (`Couldn’t load draft`,
  `Gmail took too long to respond.`, primary amber `Try again`, shared in-flight
  `Loading email draft…` state, duplicate-tap prevention, and non-timeout
  behavior: no manual retry button on Android; card-level `View details to try
  again` with sheet-level `Try again` on iOS except for unavailable/deleted
  drafts) on both Android and iOS.
- Verify sequential reviewed Gmail Google approvals (`Allow once`,
  `Don't allow`, `More actions`, `Review access`, `Move to Trash`, 10-minute
  remaining-selection restoration, and decline leaving the draft editable) and
  progressive batch header streaming on both platforms.
- On Android:
  - Verify standalone and inline batch routing across enabled, disabled, failed,
    and unavailable states, plus queued/bounced card and panel summaries.
  - Verify progressive batch summary streaming without eager full-draft loads
    for unopened rows, lazy detail load on row open with Back return, isolated
    row failures/unavailability, and clean stream cancellation on pause or
    dismissal.
  - Hold a detail read while the batch reports that draft unavailable. Verify
    its subject, recipients and body stay hidden after the late response, the
    pending send preview shows `Email draft unavailable` while the stream is
    held, and other selected drafts stay selected.
  - For both Send and Discard, deliver a stale two-draft tap after a row
    fails and loses its selection. Verify that recovery cannot reopen the
    dialog and a fresh tap acts only on the remaining selection.
  - While Gmail approval is pending, make a later draft unavailable. Advance
    to the next approval, close the panel, then restore access and reopen.
    Verify that the next Send preview excludes both the processed draft and
    the recovered draft. Repeat with access lost while the panel is closed.
  - Verify bounce recipient expansion (`All N recipients bounced` vs. partial
    lists), batch filtering/pagination/selection persistence, bulk Send partial
    outcomes, and sequential bulk Discard (including Outlook post-delete
    checks).
  - Verify filled `Send`, `Try again`, and one-time Google approval actions,
    tonal red `Discard` / `Move to Trash` / denial, muted card details and
    `Reconnect`, green `Sent` in the panel, the `16dp` card glyph and chevron,
    and the neutral logo tile, in light and dark themes.
  - Verify draft content rendering, selection `Quote`, CID image reload on Gmail
    draft replacement, full-screen vs. panel attachment preview, `Check status`
    reconciliation, and `320dp` / `200%` wrapping in light and dark themes.
  - In both attachment previews, verify that choosing a destination before or
    after reload saves the same file once. Replacing a Gmail message must
    leave the original destination untouched, even if the attachment bytes
    change before the new message ID arrives.
- On iOS:
  - Check short and long reviewed Gmail drafts (full-height `"Draft"` / `"Email"`
    sheet, inline `"Send this email?"` confirmation, large text stacking, known
    empty, named, and missing attachment details) and plain non-reviewed single
    drafts (system confirmation dialog, non-clickable attachment counts, static
    web reconnect note). Verify canceling leaves the draft unsent and sending
    requires a fresh confirmation.
  - Verify batch segmented control (`All` / `Draft` / `Sent`),
    `Select all ready`, `Expand all` / `Collapse all`, infinite scroll (+20),
    expandable `Email details` disclosure lazy loading and per-row
    `Discard`/`Send`, pinned Send-only footer (`Send all (N)` /
    `Send selected (N)`), neutral outline denial + `chevron-down` `More actions`
    Google approval footer, compact destructive bounce row (`Bounced for …`),
    and shipped copy (`Check draft status`, `Could not load email draft.`,
    `Each recipient gets their own email.`, `N sent · M not sent`).

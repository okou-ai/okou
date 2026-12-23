# Conversation cards

## Links and trusted actions

Render inline links in underlined `bodyLarge` `Primary` with a `2dp` focus
outline and native text-link interaction. Recognize Markdown links and bare
`http(s)` URLs or trusted platform relative paths outside code blocks and
inline code spans, respecting CJK/Unicode delimiters and trimming trailing
prose punctuation without stripping signature characters.

- **Streaming bare URLs:** Hold a bare URL at the active stream tail as plain
  text until a clear boundary arrives (whitespace, unmatched closing delimiter,
  table pipe, supported inline HTML tag, or finalized persistence) while
  promoting closed Markdown links and closed emphasis wrappers immediately.
- **Chat & message links:** Transparent `OnSurface` inline chips with `16dp`
  `chat` icon (`4dp` gap), wrapping naturally, jumping to the target chat or
  message and restoring draft/anchor/focus on return (case-insensitive chat
  IDs; explain unavailable targets in the source). Keep remote-device approval
  and Gmail attachment picker links out of plain chat-jump routing.
- **External & provisional links:** External URLs and valid platform links
  without a native card use
  [External links](../shared/layout-and-navigation.md#external-links). During a
  new chat's unconfirmed first send, render links whose handlers depend on a
  confirmed chat as plain text while keeping independent previews and mail
  review active; linked images still open in the gallery if their outer link is
  unavailable.
- **Tables & invalid action links:** Inside Markdown tables, keep bare artifact
  and valid action links inline (invalid actions render as plain text). Outside
  tables, render malformed, retired, cross-chat, or cross-member action URLs as
  a read-only `Action unavailable` card using the shared action-card container,
  omitting empty wrapper punctuation/quote borders around standalone cards.
- **Artifacts in replies:** Keep artifact cards in reading order (including
  previewable inline links inside tables in the
  [reply preview sequence](artifacts.md#continuous-browsing)).
  Retain table image artifact cards when earlier replies collapse unless the
  latest reply already shows the same artifact.

## Conversation resource cards

Within one reply, leave `8dp` between adjacent cards and `12dp` between a
card and text. Use the same spacing across saved workflow cards, Markdown
content and artifact cards retained from collapsed work.

Artifact, mail draft, saved workflow and Cloud Browser preview cards share
a `Surface` with `16dp` corners, a `1dp` `OutlineVariant` border and `0dp`
elevation. Use the full reply width, capped at `480dp` for a screenshot or
diagram frame. The open action has a ripple and a `2dp` focus outline.

- **Open target:** When the entire card opens, all four corners of the
  target follow the card. When a header opens above a workflow recap or a
  [mail retry row](mail-review.md#gmail-read-timeouts), round only the top
  two corners of the target, ripple and focus outline to `16dp`. The lower
  edge meets the body squarely. Keep the outer card rounded on all sides
  and the body outside the open action.
- **Header:** `>= 60dp` tall, `12dp` horizontal / `8dp` vertical padding, `8dp`
  gaps, `20dp` leading icon or `32 × 32dp` thumbnail (`8dp` corners on
  `SurfaceContainerHigh`), wrapping `bodyMedium` SemiBold (`600`) title, `2dp`
  gap to wrapping `bodySmall` supporting text, trailing `24dp` `chevron_right`
  (in-app) or `20dp` `open_in_new` (browser) in `OnSurfaceVariant`.
- **Status roles:** `OnSurfaceVariant` for supporting text, stopped states, and
  temporary read failures; `Primary` for live status; `Error` for actionable
  account/auth issues and confirmed email bounces (`Bounced`).
- **Cold-start cached history:** Reserve valid standalone mail and Cloud
  Browser card slots with the `250ms` static skeleton (no open action) until
  workspace access settles.

### Workflow recaps

Show saved workflows and the final confirmation together under one reply
header, after the expandable work history. Keep the cards visible when
history is collapsed. Within one run, a later save of the same workflow
replaces its previous recap, including across follow-up prompts. Keep other
workflows, unidentified recaps and earlier runs intact.

- Use the resource card surface. Only the header opens the workflow, using
  the same detail and Back behavior as a workflow trigger. Back restores
  the reading position. Restore focus to the header only for keyboard or
  D-pad navigation. Show a workflow symbol, the saved title and, when
  different, the short name in monospace.
  Omit the chevron and action when the workflow is unavailable or unidentified
  and in share selection and review.
- Apply [reply action spacing](conversation.md#reply-actions) to the last
  visible block. A recap counts as a framed card. When a user selects text
  inside a card, [Quote and Fork](conversation.md#selection-quote-and-fork)
  target that saved message. Keep the selection or keyboard focus on the
  same card when another card or a confirmation arrives, including when
  a new save replaces the first card in the reply. If a user taps
  an attachment as it moves below the reply, open the preview at the
  tapped item in the original gallery.
- Show each connector once in a wrapping row of read-only labels. Use the
  public catalog name when already available, otherwise a readable name
  such as `GitHub`. Use the same name on each step and in share previews
  without loading the catalog for a recap.
- Number steps in `bodyMedium` with `OnSurfaceVariant` text. Use `OnSurface`
  for the workflow symbol and step titles, and `OnSurfaceVariant` for
  optional `bodyMedium` descriptions. Follow the
  [recap typography](../shared/foundations.md#registered-typography-exceptions)
  and [read-only label colors](../shared/foundations.md#color-exceptions).
  Separate distinct outputs with a divider and show each with a check mark.
  Wrap long labels and descriptions at narrow widths and large font sizes.
- Find and Copy use readable saved text, including steps and outputs. Keep
  diagrams and internal identifiers out of that text. Copy reply includes
  the cards and confirmation in order. Share reply includes these results
  with their prompt. In Share conversation, each card and the confirmation
  can be selected separately. Keep the current reply in view as it splits
  into choices and restore the reading position on exit. A follow-up can
  still be running while an earlier answer is shared. User examples and
  incomplete or invalid summaries keep their ordinary message formatting.

## Conversation action cards

Inline approval and action cards (and failure recovery cards) share one
container: `Surface`, `1dp` `OutlineVariant`, `12dp` corners, `16dp` horizontal
/ `12dp` vertical padding, `titleMedium` heading, wrapping `bodyMedium` body
and status.

- **Actions & modals:** Place inline actions `8dp` below content (`8dp`
  wrapping gaps): filled `Button` first, secondary `OutlinedButton` after.
  Standalone review panels use the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  with end-aligned footers (`Cancel` before primary confirmation, `8dp` gaps).
  Open at most one card overlay/panel at a time (sharing one exclusive lock
  across builtin connectors, custom connectors, and mail reconnects); keep
  live status active if the card scrolls offscreen; leaving the chat closes
  overlays and discards unsent form drafts while submitted writes/verifications
  may still settle.
- **Loading & status semantics:** First uncached reads stay blank until `250ms`
  then show a static skeleton bar with a localized accessibility label;
  refreshes keep usable details visible. Use `OnSurfaceVariant` for
  descriptions, read failures, pending/expired/stale statuses, and `Error` for
  write failures/rejections and actionable account errors. Browser launch
  failures show `Couldn’t open a browser.` in the conversation Snackbar without
  altering card height or status.
- **Input status for Options and non-member questions.** Check unanswered
  requests on activation and realtime resync. Duplicate cards share one
  [bounded read](../shared/state-and-feedback.md#automatic-retries). Stop
  retrying when the last card or panel leaves, submission starts, or a
  receipt settles the request. If temporary failures exhaust the retries,
  keep choices and drafts and politely announce
  `Couldn’t check this request. You can still submit.`
  If access is denied or the request is gone, cancel queued checks, dismiss
  its panel, discard the selection or draft and show `Action unavailable`.
  Keep it unavailable through failed checks until access is confirmed or
  a receipt settles the request.
- **Deterministic follow-up contract:** Every action-card follow-up belongs to
  one request in one chat (a later message with identical text starts a
  separate request) and submits under a deterministic event identity so
  user-initiated retries deduplicate cleanly. Recognize recorded chat-history
  outcomes (`Follow-up sent`, `Follow-up rejected`, `Follow-up revoked`)
  passively without background receipt polling or automatic post-failure retry
  loops. When a follow-up fails, end the local attempt, report the failure,
  preserve any confirmed grant, and keep `Continue` available for explicit
  retry.

## Cloud Browser session preview

Promote trusted current-chat browser session links (bare or Markdown, outside
tables) to a [resource card](#conversation-resource-cards) (`480dp` max width,
leading `language`, trailing `24dp` `chevron_right` in `OnSurfaceVariant` when
opening in the [authenticated in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview),
or `20dp` `open_in_new` when falling back to Custom Tabs) with a fixed `16:10`
`SurfaceContainerHigh` screenshot frame beneath the header.

- Status roles: `Primary` for `Live`, `Error` for `Authorization required`,
  `OnSurfaceVariant` for `Stopped` and `Couldn’t load browser details.` (no
  manual retry button).
- Fade newly loaded screenshots in over `150ms` decelerating (immediate at
  reduced motion) without animating frame size; a missing/failed screenshot
  keeps the placeholder without changing session status.
- Refresh mounted cards on foreground return (including returning from the
  authenticated in-app WebView), session updates, and realtime resync without
  acquiring a viewer, extending leases, or resuming runs. Tapping opens the
  trusted first-party Okou web link in the authenticated in-app WebView when
  supported, falling back to Custom Tabs in every state (and reporting
  `Couldn’t open a browser.` on launch failure).

## Remote device access

Show trusted current-chat remote-device requests in an
[action card](#conversation-action-cards) displaying device name, requested
service scope (`Run commands`, `Access files`, `Forward any reachable TCP
port`, `Remote desktop`, `Resources`) or unified Mac access summary, and
wrapping request reason. Display URL-declared service scopes immediately while
the directory loads to keep card layout stable.

- **Single requests:** When multiple policy-allowed durations are available (or
  a previously chosen duration is no longer allowed after policy tightening),
  show the shared `Access duration` selector row (`1 hour`, `24 hours`,
  `7 days`, `14 days`, `30 days`, `Always`, constrained by device limits;
  persisted in the card model across scroll-off) inline with `Allow` and
  `Cancel` (in-session dismiss); when only `1 hour` is allowed and selected,
  omit the selector and show `Allow for 1 hour` and `Cancel`. Keep submitting
  state (`Allowing access…`) active across post-approval refresh until
  confirmed, then show `Access allowed` or send the optional follow-up. If an
  active grant already exists with no recorded follow-up, offer `Continue`.
- **Batch requests:** Show the device and
  permission counts with the `250ms` skeleton while loading, then a filled
  `Review` button opening the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  through the single-overlay host (grouping entries by device with `titleMedium`
  device headings, `titleSmall` operation scopes, reasons, granted badges,
  in-body `Access duration`, and a pinned `Cancel` / `Allow` or `Continue`
  footer with reserved status height and focus restoration on close).
- **Offline computers:** Treat an owned computer as offline only if it has
  at least one desktop connection and all its connections are confirmed
  offline. Keep the device, scope, reason and duration visible. Show a disabled
  `Offline` action for a single request. Keep `Review` available for a batch,
  mark each affected permission `Offline` and disable the entire grant, even
  in an already open panel. Keep the selected duration and restore eligible
  actions in place when the computer reconnects.
- Shared computers, computers without a desktop connection and unknown or
  failed presence checks keep their existing permission and duration rules.
  Recheck visible requests on refresh, return to the app and host changes.
  Preserve submitted and cancelled outcomes.
- Show `Action unavailable` for missing devices,
  denied/unsupported scopes, mismatched connection vs. per-service vs. unified
  Mac policies, invalid parameters, or retired legacy Desktop Shell / Computer
  Use links (explaining that retired links are no longer valid and keeping them
  inert everywhere without opening a browser).
- Refresh on foreground return and device policy updates; restore approval
  controls automatically if a timed grant expires or a denied policy is
  re-opened.

## Connector and permission requests

- **Builtin & custom connect/reconnect cards:** Show connector name, brand mark
  (custom connectors render validated custom icons with a deterministic
  monogram fallback), account display name + distinct email/username, and
  `Reauthorization required` when unhealthy. A healthy default account (or
  connected managed integration) allows continuing directly (or shows
  `Connected` when no follow-up exists). If this card still has a pending
  authorization, tapping it reopens that panel even when a refresh shows a
  healthy default. After verification, on `Continue` and on message retry,
  check the target again before sending. A refresh started before the action
  cannot confirm it. If another change arrives during this check, read again.
  Only continue with the same healthy account or managed integration. If the
  default disappears, offer connection again. Keep the action disabled when
  the check fails. A confirmed first send stays with its original chat across
  navigation.
  If the panel closes without verification, check any default seen during
  authorization again before offering `Continue` or showing `Connected`.
  Losing access ends automatic continuation for the pending authorization.
  Recheck unavailable cards on return or a matching change. After access
  returns, show any recorded outcome or wait for a new user decision. If the card
  observes a different default while verification is pending, show the new
  account and wait for the user to continue or authorize it. A tap on
  `Connect` can only open the panel, even if `Continue` becomes available
  before the tap is handled. Explicit reconnects stay bound to the requested
  account.
  Unhealthy accounts open the connector authorization panel (supporting OAuth,
  automatic, manual with protected secret entry and in-memory cleanup on
  dismissal, and no-sign-in modes). Integration-managed connectors whose
  reconnect is unsupported render targeted reconnect cards as `Action unavailable`.
- **Member-wide access:** Explain workspace scope before approval (removing the
  scope note once confirmed or recorded), offer the shared `Access duration`
  selector (`1 hour`, `24 hours`, `7 days`, `Always`, persisted in the approval
  store across scroll-off and aligned flush with inline card content), and offer
  `Continue` if the current policy already allows the account. Recheck an
  unavailable account on return or a matching change, even before the first
  approval. After access returns, show the current review or recorded outcome
  without automatically approving or sending.
- **Single & batch firewall permissions:** Show connector, permission, optional
  method/path/reason, and current explicit decisions. Batch reviews group
  unique valid entries by connector in the shared adaptive panel (any malformed
  entry renders the batch `Action unavailable`). Allow requests offer the shared
  `Access duration` selector row (`ListItem` padding in panels, stacking the
  selected value below `Access duration` in narrow or large-text layouts without
  hiding the label) opening the `244dp` anchored duration menu (`1 hour`,
  `24 hours`, `7 days`, `Always`; omitted on deny requests). Retain confirmed
  groups across partial-save retries, keep duration editable until the first
  group saves, show local expiry for active grants, disable confirm during
  policy refreshes, close to `Action unavailable` if a target connector
  disappears, and show `Request saved` for follow-up-free requests while all
  decisions still match (restoring `Review` if any timed grant expires).
  Apply only outstanding decisions from the confirmed review. Recheck changes
  during verification, token lookup or a save before writing the next group
  or continuing. Use all grants returned for the saved connector. Skip grants
  that now match without changing their duration. Require a new review if a
  previously satisfied permission is needed again.
- **Retrying a connector message:** Check access again on explicit retry,
  including after missed notifications. Keep `Continue` disabled during the
  check or if it fails. A retry can only send the original message once.
  If access has changed, restore the appropriate permission or connection
  action. Show a changed default account for confirmation before continuing.
  A targeted reconnect must still match its verified account. A recorded
  message outcome prevents another send. Keep that outcome with the card
  across chat switches, even if it arrives while the card is unavailable
  after a send error and the next transcript does not include it yet. Keep
  the card unavailable until a successful access check. When access returns,
  show the recorded outcome without repeating the permission change or message.

## Personal banking access

Show `Personal banking access`, the requested purpose verbatim, and
`Read-only access · Automation runs off` in an action card (unavailable if
disabled, malformed, or cross-chat).

- `Connect bank` opens Mastercard Data Connect in Custom Tabs (never embedding
  credentials), refreshing status on return (`Waiting for bank connection…`
  while pending; `Connect bank` stays usable to restart abandoned visits;
  healthy accounts remain selectable while another institution needs repair).
- `Select accounts` / `Manage` opens a
  [mixed form sheet](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
  listing repair notices, healthy account checkboxes, and the duration selector
  (`1 hour`, `24 hours`, `7 days` default, `30 days`). New requests start
  unchecked; `Change` prefills healthy accounts only while the current grant is
  unexpired. Keep user edits intact across refreshes while dropping removed
  accounts and leaving newly added accounts unchecked.
- `Allow access` confirms active count and local expiry; `Revoke` uses
  destructive confirmation and clears prefilled selections. Failed writes keep
  drafts editable with no secondary re-read lock. After verified access,
  `Continue` explicitly sends the follow-up (never auto-sent on approval).
  Expired grants return to account selection on refresh or before actions.

## Cloud Browser input requests

Show destination website origin, title, and reason with `Enter input` and
`Cancel`. `Enter input` opens a
[mixed form sheet](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
(`Cancel` / `Apply`) populated from live page controls (text, numbers
normalizing leading decimal points, native date/time pickers + text, selects,
radios, checkboxes respecting disabled options, range, color presets in `24dp`
`Outline` circles inside `48dp` targets with high-contrast `18dp` checkmarks
synced with hex input, and file pickers supporting Keep / Choose files / Clear
with accepted types and size limits). Protect password/OTP entry with secure
window policy, temporary reveal toggle, and in-memory clearing on close.

Applying writes values to the page without submitting the site form. Surface
validation errors beside fields (or offer re-checking page controls after
website rejection), offer `Check status` while server-reported `Applying` runs,
distinguish applied/cancelled/changed/uncertain/expired/unavailable states, and
offer `Continue` for any missing follow-up.

## MCP form elicitation requests

Show the supplied title, if any, and the source and message. Member cards
load the signed-in user's form automatically on activation, foreground return,
and realtime resync. Duplicate cards share the read and a known transcript
receipt skips it. Show the delayed skeleton during loading, `OnSurfaceVariant`
`Couldn’t load this request.` with no manual retry button after bounded read
failure (matching sibling action cards), and `Action unavailable` for expired
or mismatched requests.

- **Tool grants** show the connector and tool name, workspace scope and
  duration selector immediately. Keep the menu open and preserve the selection
  when the matching form loads. Never display arguments or account IDs.
  Enable `Allow and continue` and `Don't allow` only after the saved target matches.
  Only an explicit grant runs native reverification.
- **Service confirmations** take their question, context and choices from
  the authenticated response. They never grant tool access.
- **Google approvals** offer direct actions for verified Gmail requests with
  standard approval choices. Other Google Workspace requests use the same
  layout when native approvals are enabled for them. Keep regular form
  controls for other questions.
  - For Gmail, show the requested operation as the single heading beside a
    mail icon. Align the wrapping `Gmail · account` line and the approval
    reason with the heading. Leave an `8dp` gap between account and reason.
  - Show `Allow once`, the available persistent choices, then `Don't allow`.
    Use `Always allow` when the heading names the operation and the only
    persistent choice covers that operation. Distinguish reading a draft
    from sending it and selected recipients from any recipient. Preserve
    custom prompts, policy text and unfamiliar labels.
  - Tapping any choice, including denial, submits it immediately.

Save the member's decision before reporting it in Chat. Show the decision
in the chat bubble and keep internal commands hidden. If delivery stops,
offer `Tell Okou I approved` or `Tell Okou I declined` to send the saved
decision without answering the form again.

Ordinary and provider forms use these controls.

- **No fields:** `Submit` and `Decline` on the card.
- **Single required choice (`<= 4` options):** Labeled native radio rows on the
  card. Disable `Submit` until the user has an answer.
- **Larger forms:** `Answer` opens a
  [mixed form sheet](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
  (`Cancel` / `Submit`) supporting strings, numbers, choices, checkboxes, and
  native date/date-time pickers (applying device time-zone offsets).
- **Write-in answers.** With ChatForms enabled, ordinary chat questions
  include a labeled, single-line text field below the radios, dropdown or
  checkboxes. Keep member and tool confirmations, Google Workspace approvals
  and other provider forms limited to their supplied options.
  - For single choice, typing a nonblank answer clears the selection. Deleting
    the answer leaves the question unanswered. Choosing a preset clears the text.
  - For multiple choice, keep checked options and append one typed answer.
    Trim whitespace, resolve exact option labels to their values, and count
    each distinct answer once when enforcing selection limits.
  - Ignore blank input. Retain the text and selections after a failed send.
    Show known answers by label and other answers as trimmed text in the
    submitted message and conversation history.
  - If a status check restores access while the card is visible, show the
    empty write-in field again alongside the original choices and defaults.
- **Optional chat questions.** Use `Clear` below a selected radio group or
  dropdown to remove only that answer. Keep other edits intact. When all
  questions are optional and the form is valid with no answers, replace
  `Submit` with `Skip all`. Reserve space for both labels. `Skip all` declines
  the questions without sending values. `Submit` sends only the answers
  provided. The receipt shows `Skipped` for each unanswered question.
  The sheet’s `Cancel` closes it without sending a decision. While a sheet
  submission is pending, keep the card’s button labels unchanged and show
  progress in its status row, even if navigation closes the sheet.
- `Decline` or `Decline to answer` refuses the request. `Cancel request`
  dismisses it without answering. Neither sends field values. Show
  `Response submitted`, `Follow-up rejected`, or `Follow-up revoked` on
  settlement. Preserve drafts for retry when a write fails.
- **Non-member questions and structured receipts.** Apply the
  [input status rules](#conversation-action-cards) to ordinary questions.
  Member approvals use their own verified form. Check delivery only when
  recovering a saved decision with no receipt in the conversation.
  Accepting or declining an eligible non-member chat question (excluding
  provider approval choices) sends a structured question-and-answer message
  with a plain-text fallback. History shows verified replies as muted questions
  over medium-weight answers inside the user bubble (preserving selection,
  copy, Find, and Share fidelity).

## Options preview and confirmation

With ChatForms enabled, a valid top-level `okou-options` fenced block in an
assistant reply uses the same Options card. Keep an unfinished block hidden
while streaming, including in Copy reply and conversation Find. Disabled,
malformed and nested examples retain ordinary code behavior.

For these inline cards, Copy reply, conversation Find and the local Share
preview use the title, visible choice label, active preview text and optional
note in reading order. Keep visible URLs and the labels of links without
adding hidden destinations. Omit JSON, internal identifiers and inactive previews.
While a cached chat shows a placeholder or the card is unavailable, omit
that card's text. Each occurrence keeps its own selection. A delayed prompt
must not restore a choice that the card has already marked rejected or
revoked. Returning to Find after changing a choice refreshes the matches.
If there is no text to copy, leave the clipboard intact and show the copy
error. Share remains read-only and these text operations never activate a card.

Show trusted current-chat options payloads in an
[action card](#conversation-action-cards) (rendering malformed, oversized,
or cross-chat links outside tables as `Action unavailable`, while keeping valid
table links inline):

- **Option switcher (multiple options):** Show the active option label in the
  shared outlined selection field below the title, opening an
  [adaptive single-choice panel](../shared/components.md#switches-and-single-choices)
  through the single-overlay host with two-line radio rows displaying each
  option’s label and optional description (auto-closing and returning focus on
  selection or settlement).
- **Preview & note:** Render the active option’s Markdown inside a
  `SurfaceContainerLow` (`12dp` corners, `12dp` padding, `320dp` max height
  with vertical scroll resetting on option switch) with raw HTML kept literal
  and nested action/artifact/HTML-preview cards disabled. Highlight non-blank
  `{{template variable}}` spans outside code with `TertiaryContainer` /
  `OnTertiaryContainer` (`Medium` weight; see
  [color exceptions](../shared/foundations.md#color-exceptions)), followed by
  any optional note in `bodySmall` `OnSurfaceVariant`.
- **Actions, prefill, and reconciliation:** While checking uncached input
  status for the request, keep the preview visible with the `250ms` footer
  skeleton. Apply the [shared input status rules](#conversation-action-cards)
  to retries, failures, and access changes. Pending cards show the primary
  filled confirm button first and any optional secondary outlined prefill
  button second (`8dp` wrapping gaps); prefill substitutes the active option
  label into the template and inserts/focuses the composer without auto-sending.
  Confirming submits a deterministic selection message keyed to the request.
  Settled cards lock controls and pair the submitted label (or
  `Selection submitted`) with a
  [decorative check](../shared/foundations.md#color-exceptions) in a single
  polite live region. Rejected and revoked receipts use shared follow-up notes.
  Failed writes show an `Error` live-region note and keep the chosen option
  ready for retry.
- **Confirmation message:** Show the original title above the selected label
  using the question-and-answer bubble while keeping callback metadata hidden.
  Copy, Find, and Share use the visible title and answer. Reopening restores
  the confirmed preview from Web or Android receipts (including older
  text-only receipts) while preserving any visible text that does not match its
  adjacent receipt.

## One-run Gmail attachments

- When Gmail attachment review is enabled, show an inline card for a single
  standalone `#gmail-attachment?...` request in a completed assistant event
  in the current writable chat. Show sender, exact filenames and the next-run
  access limit of 24 hours. Do not promote examples inside code or tables.
- Check the event with Okou before enabling consent. Only an explicit allow
  can start the normal Gmail connector for the indicated account. Use its
  existing provider UI without an intermediate sheet. Closing the card,
  refusing OAuth, an expired attempt or a mismatched account cannot resume.
- When a decision arrives from another device, replace the controls on the
  original chat and reply with `Files submitted for one run.` for a submission
  or `This request is closed.` for a rejection or revocation. Keep the result
  when the card returns to view or the app returns to the foreground.
- The server creates one input in that chat. Never synthesize a composer
  message or repeat a write on an ambiguous response. Keep the picker below
  independent.

## Gmail attachment picker

Promote trusted current-chat Gmail attachment picker links (bare or Markdown,
outside tables) in assistant replies to an
[action card](#conversation-action-cards) displaying `Add a Gmail attachment`,
short guidance copy (`Choose a saved file. Review it in chat before sending.`),
and a primary filled `Choose file` button:

- Cross-thread, malformed, query-bearing, untrusted-origin, and user-message
  variants stay out of native picker promotion, and attachment picker links
  never misroute as plain chat-jump links (keeping normal chat, message, and
  run anchor links unaffected).
- Tapping `Choose file` launches the active chat composer’s native multi-file
  document picker (matching the composer’s `Files` attachment flow). Disable
  `Choose file` when composer attachment picking is unavailable (share mode,
  reply share sheet, provisional/unconfirmed or read-only state, unloaded draft
  journal, missing attachment service, or an active picker/camera session).

## Cloud Browser authorization and usage resets

- **Cloud Browser authorization:** Verify against source chat before enabling
  `Allow Cloud Browser` (with in-session `Cancel`), refreshing on foreground
  return and realtime catch-up, and offering `Continue` if already approved
  without a recorded follow-up.
- **Codex usage resets:** Display the linked Codex account's usage windows,
  renewal, and reset credits (omitting the `Model account` row rather than
  showing an account UUID when both name and email are hidden; explaining
  unavailability for non-Codex accounts). Confirm via the shared reset dialog,
  refresh the account immediately after confirmation while keeping the outcome
  visible, and offer `Check original reset` with the link's idempotency key on
  uncertain outcomes (distinguishing already-redeemed requests).

## Billing and Link Wallet handoffs

- **Workspace plan card:** Displays current plan name, refreshes on billing
  changes or resync (`Couldn’t check the workspace plan.` on read failure), and
  opens plan comparison via
  [Authenticated first-party in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  (falling back to Custom Tabs) when upgrades are available. Presentation
  paywall upgrade links promote to the same card preserving their destination
  URL and keep `Compare plans` available on limited free workspaces (while
  absent or malformed upgrade links follow standard plan-card availability).
- **Link Wallet cards (consent, spend approval, hosted verification):** Show
  the `250ms` static skeleton (`Checking request…`) before first status, open
  the provider link in Custom Tabs (`Open Link` for fallback/hosted actions),
  and recheck on return or wallet updates. On uncached read error show
  `Couldn’t check authorization.` while keeping the link reachable (disabling
  `Open Link` with `Checking request…` while refreshing). Distinguish pending
  from `Approved. Waiting to continue.` and require explicit `Continue` for the
  post-consent follow-up.

## Verification

- Check that connector names agree across the summary and steps with and
  without catalog data. Verify the entire lower edge of the header opens the
  workflow, the body stays independent and keyboard focus follows the header.
- Verify a saved workflow next to another workflow, an artifact card or a
  text confirmation. Check the card and toolbar gaps, text selection on a
  step, read-only share previews and the reading position when opening and
  closing Share conversation. At the start of a long chat, verify that the
  first card returns to the same position when the composer reappears.
- Verify streaming bare URL boundaries, table inline link preservation,
  `Action unavailable` cards (including retired legacy links), cold-start
  skeleton placeholders, and saved workflow recap spacing/selection/sharing.
- Verify Cloud Browser preview statuses and aspect ratio, Remote device single
  and batch grants (including offline/reconnect transitions), builtin/custom
  connector auth modes and exclusive overlay locking, firewall batch review
  during permission changes on the same or another connector, retries after a
  grant is renewed or revoked, and banking selection/revocation.
- Clear an optional radio or dropdown choice while editing another answer.
  Verify the receipt after submitting that answer and after skipping all.
- Verify Cloud Browser input forms, MCP inline/sheet forms and member
  confirmation (automatic activation/foreground/resync recovery with
  `OnSurfaceVariant` load failure and no manual retry button, reverification,
  saved-decision callback recovery), Options preview/switcher/prefill/receipt
  reconciliation, Gmail attachment picker, Codex idempotent reset, Workspace
  plan / presentation paywall cards, and Link Wallet consent continuation.
- Approve a one-run Gmail attachment on Web while its review stays visible
  on Android. Verify that `Allow once and continue` disappears without a tap,
  other requests remain usable and returning to the chat shows one input.
- Check that a long Gmail address wraps without obscuring the reason or
  actions. Verify that distinct scopes remain clear and each choice sends
  the displayed decision once.
- Verify error vs. supporting color roles, passive chat-history settlement, and
  wrapping/reachability across light/dark, compact height, and `320dp` at
  `200%` font scale.

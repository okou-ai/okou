# Conversation cards

## Links and trusted actions

Render inline links in the `link` blue at the surrounding text size, without an
underline, with a `2dp` focus outline and native text-link interaction.
Recognize Markdown links and bare `http(s)` URLs or trusted platform relative
paths outside code blocks and inline code spans, respecting CJK/Unicode
delimiters and trimming trailing prose punctuation without stripping signature
characters.

In user messages and notes below quotes, link bare addresses in place.
Keep the original prose and punctuation visible. A saved reference name
that looks like a URL or Markdown remains a literal label. Only its
[bound item](conversation.md#structured-feedback-and-inline-references)
can open. Keep the saved reference's colors and weight. A focused URL
uses the surrounding text color inside the focus outline. While text is
selected, use that color for URLs in the message so they stay readable
on the selection fill. Keep quoted excerpts, invalid actions, share
selection and snapshot previews free of these links. Long press selects text.

- **Streaming bare URLs:** Hold a bare URL at the active stream tail as plain
  text until a clear boundary arrives (whitespace, unmatched closing delimiter,
  table pipe, supported inline HTML tag, or finalized persistence) while
  promoting closed Markdown links and closed emphasis wrappers immediately.
- **Chat & message links:** Transparent `OnSurface` inline chips with `16dp`
  `message-circle` icon (`4dp` gap), wrapping naturally, jumping to the target chat or
  message and restoring draft/anchor/focus on return (case-insensitive chat
  IDs; explain unavailable targets in the source). Keep remote-device approval
  and Gmail attachment picker and trigger links out of plain chat-jump routing.
- **External & provisional links:** External URLs and valid platform links
  without a native card use
  [External links](../../../mobile/design/shared/layout-and-navigation.md#external-links). During a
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

Artifact, mail draft, saved workflow and Cloud Browser preview cards share a
`Surface` in `CardFill` with `16dp` corners, no border and `0dp` elevation at
the full reply width. The open action has a ripple and a `2dp` focus outline.

- **Open target:** When the entire card opens, all four corners of the target
  follow the card. When a header opens above a workflow recap or a [mail retry
  row](mail-review.md#gmail-read-timeouts), round only the top two corners of
  the target, ripple and focus outline to `16dp`. The lower edge meets the body
  squarely. Keep the outer card rounded on all sides and the body outside the
  open action.
- **Header:** `>= 60dp` tall, `12dp` horizontal / `8dp` vertical padding, `8dp`
  gaps, `20dp` leading icon or `32 × 32dp` thumbnail (`8dp` corners on
  `SurfaceContainerHigh`), wrapping `bodyMedium` SemiBold (`600`) title, `2dp`
  gap to wrapping `bodySmall` supporting text, trailing `24dp` `chevron-right`
  (in-app) or `20dp` `arrow-up-right` (browser) in `OnSurfaceVariant`.
- **Status roles:** `OnSurfaceVariant` for supporting text, stopped states, and
  temporary read failures; `Primary` for live status; `Error` for actionable
  account/auth issues and confirmed email bounces (`Bounced`).
- **Cold-start cached history:** Reserve valid standalone mail and Cloud
  Browser card slots with the `250ms` static skeleton (no open action) until
  workspace access settles.

### Result cards

Draw every result a reply names with the shared result card, media tile, and
image stack layouts, for a file the user attached and for one Okou made.

- **Covered results:** A website, slides, a PDF or a document leads with a
  `16:9` cover over its title and one supporting line that names the kind, the
  format and the size (`Slides · PPTX · 2.3 MB`); a website shows its address
  instead (`Website · lumina.okou.app`), unless the title already is that
  address. Take the shape from the link itself, so the row height never changes
  when a preview arrives.
- **Cover states:** Draw the preview the artifact list already receives. Show
  the loading ground while it loads, the kind's glyph when there is no preview,
  and a retry action when the preview failed. Opening the result never depends
  on the cover.
- **Other files:** A spreadsheet, data file, archive, database, audio or text
  file is the compact card without a cover.
- **Pictures and videos:** Use the fixed `200 × 180dp` tile that fits the whole
  picture on a neutral ground. Loading and failure keep that size; a failed
  tile says so and retries on tap. Consecutive pictures form a stack.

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
  [recap typography](../../../mobile/design/shared/foundations.md#registered-typography-exceptions)
  and [read-only label colors](../../../mobile/design/shared/foundations.md#color-exceptions).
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

A request in a reply is a summary card: a `16dp` glyph, the
title, and one supporting line of `status · subject` that ends with an ellipsis,
so the transcript keeps its height while a status changes. The whole card is
one target with a disclosure chevron and opens the shared approval sheet; it
decides nothing itself. The few cards that stay inline (a confirmation without
fields, a single required choice, an Options preview, the Gmail attachment
picker, and failure recovery) use the shared inline action card.

- **Approval sheet:** Group the facts in inset sections: the status with the
  glyph and color of its tone, then key-value rows, then the reason in full. Pin
  the actions below the scrolling content, the confirming action filled and
  last, the others tonal, sharing one row when every label fits and stacked full
  width otherwise. Close the sheet with its header button, Back or a swipe;
  closing never answers the request. Block closing only while an account
  selection is being saved.
- **One sheet at a time:** Requests with a draft of their own (Cloud Browser
  input, forms, banking accounts, permission batches) keep the exclusive lock
  they share with connector and mail reconnects. Keep live status active if the
  card scrolls offscreen; leaving the chat closes the sheet and discards unsent
  form drafts while submitted writes and verifications may still settle.
- **Loading & status semantics:** First uncached reads stay blank until `250ms`
  then show a static skeleton bar with a localized accessibility label;
  refreshes keep usable details visible. Use `OnSurfaceVariant` for
  descriptions, read failures, pending/expired/stale statuses, and `Error` for
  write failures/rejections and actionable account errors. Browser launch
  failures show `Couldn’t open a browser.` in the conversation Snackbar without
  altering card height or status.
- **Input status for Options and non-member questions.** Check unanswered
  requests on activation and realtime resync. Duplicate cards share one
  [bounded read](../../../mobile/design/shared/state-and-feedback.md#automatic-retries). Stop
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
tables) to a summary card (`480dp` max width, `language` glyph) with the live
page under its heading in a fixed `16:10` frame.

- Name the state in the supporting line: `Live · Open viewer`, `Stopped`,
  `Authorization required`, or `Couldn’t load browser details.` (no manual
  retry button). A session without a screenshot is the heading alone.
- Fade newly loaded screenshots in over `150ms` decelerating (immediate at
  reduced motion) without animating frame size; a missing or failed screenshot
  does not change the session status.
- Refresh mounted cards on foreground return (including returning from the
  authenticated in-app WebView), session updates, and realtime resync without
  acquiring a viewer, extending leases, or resuming runs. Tapping opens the
  trusted first-party Okou web link in the authenticated in-app WebView when
  supported, falling back to Custom Tabs in every state (and reporting
  `Couldn’t open a browser.` on launch failure).

## Remote device access

Show trusted current-chat remote-device requests as a
[summary card](#conversation-action-cards) with the device name. Its sheet
lists the requested service scope (`Run commands`, `Access files`, `Forward any
reachable TCP port`, `Remote desktop`, `Resources`) or the unified Mac access
summary, and the full request reason. Until the directory loads, the card reads
`Loading request…` at its final height and does not open. When a refresh fails
after another outcome, the sheet adds `Couldn’t check this request.` under that
outcome, since it explains the disabled action.

- **Single requests:** When multiple policy-allowed durations are available (or
  a previously chosen duration is no longer allowed after policy tightening),
  show the shared `Access duration` selector row (`1 hour`, `24 hours`,
  `7 days`, `14 days`, `30 days`, `Always`, constrained by device limits;
  persisted in the card model across scroll-off) in the sheet, with `Allow` and
  `Cancel` (in-session dismiss) in its footer; when only `1 hour` is allowed and selected,
  omit the selector and show `Allow for 1 hour` and `Cancel`. Keep submitting
  state (`Allowing access…`) active across post-approval refresh until
  confirmed, then show `Access allowed` or send the optional follow-up. If an
  active grant already exists with no recorded follow-up, offer `Continue`.
- **Batch requests:** Show the device and permission counts on the card. Its
  sheet, held by the single-overlay host, has one section per device under the
  device's name, with each operation, its reason and whether it is already
  allowed, then `Access duration`, and `Allow` or `Continue` in the footer.
  Closing the sheet returns focus to the card.
- **Offline computers:** Treat an owned computer as offline only if it has
  at least one desktop connection and all its connections are confirmed
  offline. Keep the device, scope, reason and duration visible. Show a disabled
  `Offline` action for a single request. Keep a batch open to review,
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

- **Builtin & custom connect/reconnect cards:** Name the connector, then the
  account and what a tap does (`Connect account`, `Reconnect`, `Continue`) in
  the supporting line, adding `Reconnect required` when the account is
  unhealthy. The card itself is the action. A healthy default account (or
  connected managed integration) continues directly (or shows `Connected` when
  no follow-up exists).
  If this card still has a pending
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
  Unhealthy accounts open the connector authorization
  panel (supporting OAuth, automatic, manual with protected secret entry and
  in-memory cleanup on dismissal, and no-sign-in modes; integration-managed
  connectors whose reconnect is unsupported render targeted reconnect cards as
  `Action unavailable`).
- **Member-wide access:** The sheet names the service and the account, and
  explains the workspace scope under the shared `Access duration` selector
  (`1 hour`, `24 hours`, `7 days`, `Always`, persisted in the approval store
  across scroll-off) until access is confirmed or recorded. Offer `Continue` if
  the current policy already allows the account.
  Recheck an unavailable account on return or a matching change, even before
  the first approval. After access returns, show the current review or recorded
  outcome without automatically approving or sending.
- **Single & batch firewall permissions:** The card shows the connector and the
  permission, or how many permissions a batch asks for; its sheet shows the
  optional method, path and reason, and the current explicit decisions. A batch
  groups unique valid entries by connector (any malformed entry renders the
  batch `Action unavailable`). Allow requests offer the shared `Access duration`
  row (stacking the selected value below its label in narrow or large-text
  layouts without hiding the label) opening the `244dp` anchored duration menu
  (`1 hour`, `24 hours`, `7 days`, `Always`; omitted on deny requests). Retain
  confirmed groups across partial-save retries, keep duration editable until the
  first group saves, show local expiry for active grants, disable confirm during
  policy refreshes, close to `Action unavailable` if a target connector
  disappears, and show `Request saved` for follow-up-free requests while all
  decisions still match (asking for confirmation again if any timed grant
  expires).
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

In Google Play installs, keep valid bank access links inline. Preserve the
label and destination and open the link normally, without an account sheet.
Invalid or cross-chat requests remain unavailable. The following card and
sheet apply to the website APK and debug builds.

Show `Personal banking access` as a
[summary card](#conversation-action-cards) with the current state and the
requested purpose (unavailable if disabled, malformed, or cross-chat). The sheet
repeats the purpose verbatim with `Read-only access · Automation runs off`.

- `Connect bank`, in the sheet, opens Mastercard Data Connect in Custom Tabs
  (never embedding credentials), refreshing status on return
  (`Waiting for bank connection…` while pending; `Connect bank` stays usable to
  restart abandoned visits; healthy accounts remain selectable while another
  institution needs repair).
- With accounts to manage, the card opens the approval sheet directly,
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

Show the request title and state on a
[summary card](#conversation-action-cards). While input is wanted, the card
opens a
[mixed form sheet](../../../mobile/design/shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
with the website origin, the reason and a pinned `Cancel request` / `Apply`
footer; in any other state it opens the approval sheet with those facts. The
form is populated from live page controls (text, numbers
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
  - Show the Gmail logo beside the action and wrapping `Gmail · account`.
    Name Okou in standard requests, e.g. `Allow Okou to read this thread?`.
    Show the subject and external sender warning for a single read. For a
    search, show the external result count with a disclosure that reveals
    every subject as plain text. Keep policy warnings, custom prompts,
    recipients, and unfamiliar or incomplete lists visible.
  - Put `Decline`, `Always` with a down chevron, and `Allow once` on one
    row when they fit. Stack the controls when space or text size requires
    it. Only show `Always` when persistent scopes are available. Its menu
    lists exactly the offered scopes, distinguishing one email from all
    conversations and selected recipients from any recipient.
  - Expanding details or opening the menu never grants access. Choosing a
    scope, allowing once or declining submits only that decision.

Save the member's decision before reporting it in Chat. Show the decision
in the chat bubble and keep internal commands hidden. If delivery stops,
offer `Tell Okou I approved` or `Tell Okou I declined` to send the saved
decision without answering the form again.

Ordinary and provider forms use these controls.

- **No fields:** `Submit` and `Decline` on the card.
- **Single required choice (`<= 4` options):** Labeled native radio rows on the
  card. Disable `Submit` until the user has an answer.
- **Larger forms:** A [summary card](#conversation-action-cards) opens a [mixed
  form
  sheet](../../../mobile/design/shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
  (`Decline to answer` / `Submit`, with `Cancel request` below) supporting
  strings, numbers, choices, checkboxes, and native date/date-time pickers
  (applying device time-zone offsets).
- **Write-in answers.** When interactive chat forms are enabled for the
  workspace, ordinary chat questions include a labeled, single-line text field
  below the radios, dropdown or checkboxes. Keep member and tool confirmations,
  Google Workspace approvals and other provider forms limited to their supplied
  options.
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

When interactive chat forms are enabled for the workspace, a valid top-level
`okou-options` fenced block in an assistant reply uses the same Options card.
Keep an unfinished block hidden while streaming, including in Copy reply and
conversation Find. Disabled, malformed and nested examples retain ordinary code
behavior.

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
  [adaptive single-choice panel](../../../mobile/design/shared/components.md#switches-and-single-choices)
  through the single-overlay host with two-line radio rows displaying each
  option’s label and optional description (auto-closing and returning focus on
  selection or settlement).
- **Preview & note:** Render the active option’s Markdown inside a
  `SurfaceContainerLow` (`12dp` corners, `12dp` padding, `320dp` max height
  with vertical scroll resetting on option switch) with raw HTML kept literal
  and nested action/artifact/HTML-preview cards disabled. Highlight non-blank
  `{{template variable}}` spans outside code with `TertiaryContainer` /
  `OnTertiaryContainer` (`Medium` weight; see
  [color exceptions](../../../mobile/design/shared/foundations.md#color-exceptions)), followed by
  any optional note in `bodySmall` `OnSurfaceVariant`.
- **Actions, prefill, and reconciliation:** While checking uncached input status
  for the request, keep the preview visible with the `250ms` footer skeleton.
  Apply the [shared input status rules](#conversation-action-cards) to retries,
  failures, and access changes. Pending cards show the primary filled confirm
  button first and any optional secondary tonal prefill button second (`8dp`
  wrapping gaps); prefill substitutes the active option label into the template
  and inserts/focuses the composer without auto-sending. Confirming submits a
  deterministic selection message keyed to the request. Settled cards lock
  controls and pair the submitted label (or `Selection submitted`) with a
  [decorative check](../../../mobile/design/shared/foundations.md#color-exceptions) in a single
  polite live region. Rejected and revoked receipts use shared follow-up notes.
  Failed writes show an `Error` live-region note and keep the chosen option
  ready for retry.
- **Confirmation message:** Show the original title above the selected label
  using the question-and-answer bubble while keeping callback metadata hidden.
  Copy, Find, and Share use the visible title and answer. Reopening restores
  the confirmed preview from Web or Android receipts (including older
  text-only receipts) while preserving any visible text that does not match its
  adjacent receipt.

## Gmail workflow triggers

- When Gmail review is enabled in a writable chat, show an inline
  [action card](#conversation-action-cards) for a single trigger link on its
  own line in a top-level paragraph of a completed assistant reply. Exclude
  quoted examples, code, lists, tables, links to other chats, repeated
  requests and replies that also request one-run attachment access.
- Show the saved workflow and the conditions for incoming mail or the label
  being applied. Show the required email address when specified. Select a
  sole eligible mailbox automatically. For several choices, use wrapping
  radio rows with no initial selection.
- Only **Create trigger** or **Connect and create trigger** can authorize
  creation. Use the existing Gmail sign-in flow for a new or expired
  connection. Opening the card, selecting an address, **Cancel** and leaving
  sign-in unfinished create nothing. If a receipt arrives from another
  device during sign-in, release the authorization slot and ignore a late
  return from that attempt.
- Cancelling Google sign-in returns to the selected account. If sign-in
  fails or times out, show the error and keep that selection for retry.
  Show a specific message when the account does not match or a label is
  missing. After a rejection or conflict, **Review again** reloads the
  saved request and eligible accounts without submitting it.
- After creation, continue the original chat once. Show **Gmail trigger
  created** in place of approval when the chat records the result, including
  after reopening. If only creation succeeded, **Continue** sends just the
  follow-up. If a creation response is lost or its receipt does not
  match, offer **Check status** before any new approval. **Try again**
  retries a failed read. Neither action creates a trigger.

## One-run Gmail attachments

- When Gmail attachment review is enabled, show an inline card for a single
  standalone `#gmail-attachment?...` request in a completed assistant event
  in the current writable chat. Show sender, exact filenames and the next-run
  access limit of 24 hours. Keep examples in quotes, lists, code and tables
  out of the approval flow.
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

In Google Play installs, show plan, presentation upgrade, checkout and wallet
links from the agent as ordinary links. Keep their text and full destinations
in live and reopened chats, including relative plan links with query
parameters in any order. Do not add payment cards, status checks or
continuation controls. The following cards apply to the website APK and debug
builds.

- **Workspace plan card:** Displays current plan name, refreshes on billing
  changes or resync (`Couldn’t check the workspace plan.` on read failure), and
  opens plan comparison via [Authenticated first-party in-app
  WebView](../../../mobile/design/shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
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
- Verify Gmail trigger choices, cancellation, callback recovery and the
  read-only receipt on return. Open a notification for the same chat while
  the initial review is loading. The card should finish loading without
  starting sign-in or creating a trigger.
- Approve a one-run Gmail attachment on Web while its review stays visible
  on Android. Verify that `Allow once and continue` disappears without a tap,
  other requests remain usable and returning to the chat shows one input.
- Check that a long Gmail address wraps without obscuring the reason or
  actions. Review two adjacent Gmail requests, expand and collapse a list
  of external subjects and dismiss the scope menu without answering. Verify
  that distinct scopes remain clear and each choice sends the displayed
  decision once, including after a failed submission.
- Verify error vs. supporting color roles, passive chat-history settlement, and
  wrapping/reachability across light/dark, compact height, and `320dp` at
  `200%` font scale.

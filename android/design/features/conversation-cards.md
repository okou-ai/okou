# Conversation cards

## Links and trusted actions

Render inline links in the `link` blue at the surrounding text size, without an
underline, with a `2dp` focus outline and native text-link interaction.
Recognize Markdown links and bare `http(s)` URLs or trusted platform relative
paths outside code blocks and inline code spans, respecting CJK/Unicode
delimiters and trimming trailing prose punctuation without stripping signature
characters.

- **Streaming bare URLs:** Hold a bare URL at the active stream tail as plain
  text until a clear boundary arrives (whitespace, unmatched closing delimiter,
  table pipe, supported inline HTML tag, or finalized persistence) while
  promoting closed Markdown links and closed emphasis wrappers immediately.
- **Chat & message links:** Transparent `OnSurface` inline chips with `16dp`
  `chat` icon (`4dp` gap), wrapping naturally, jumping to the target chat or
  message and restoring draft/anchor/focus on return (case-insensitive chat
  IDs; explain unavailable targets in the source). Keep remote-device approval
  and `#gmail-attachment` links out of plain chat-jump routing.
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
  [reply preview sequence](artifacts-and-viewers.md#continuous-browsing)).
  Retain table image artifact cards when earlier replies collapse unless the
  latest reply already shows the same artifact.

## Conversation resource cards

Within one reply, leave `8dp` between adjacent cards and `12dp` between a
card and text. Use the same spacing across saved workflow cards, Markdown
content and artifact cards retained from collapsed work.

Artifact, mail draft, and saved workflow cards share one container: `Surface`,
`16dp` corners, `1dp` `OutlineVariant` border, `0dp` elevation, full reply
width, single clickable target with ripple and `2dp` focus outline.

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

### Result cards

Draw every result a reply names with the shared `OkouResultCard`,
`OkouResultTile` and `OkouImageStack`, for a file the user attached and for one
Okou made.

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
- Show each connector once in a wrapping row of chips. Follow with numbered
  steps, their connector badges and optional descriptions. Separate distinct
  outputs with a divider and show each with a check mark. Wrap long labels and
  descriptions at narrow widths and large font sizes.
- Find and Copy use readable saved text, including steps and outputs. Keep
  diagrams and internal identifiers out of that text. Copy reply includes
  the cards and confirmation in order. Share reply includes these results
  with their prompt. In Share conversation, each card and the confirmation
  can be selected separately. Keep the current reply in view as it splits
  into choices and restore the reading position on exit. A follow-up can
  still be running while an earlier answer is shared. User examples and
  incomplete or invalid summaries keep their ordinary message formatting.

## Conversation action cards

A request in a reply is a summary card, as iOS draws it: a `16dp` glyph, the
title, and one supporting line of `status · subject` that ends with an ellipsis,
so the transcript keeps its height while a status changes. The whole card is
one target with a disclosure chevron. It decides nothing itself. Use
`ConversationApprovalCard` with `ConversationApprovalSheet`; the few cards that
stay inline (a confirmation without fields, a single required choice, an Options
preview, the Gmail attachment picker and failure recovery) use
`ConversationActionCard`.

- **Approval sheet:** Group the facts in inset sections: the status with the
  glyph and color of its tone, then key-value rows, then the reason in full.
  Pin the actions below the scrolling content, the confirming action filled and
  last, the others outlined, sharing one row when every label fits and stacked
  full width otherwise. Close the sheet with its header button, Back or a
  swipe; closing never answers the request. Block closing only while an account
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
  trusted `WEB_ORIGIN` link in the authenticated in-app WebView when supported,
  falling back to Custom Tabs in every state (and reporting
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
  no follow-up exists). Unhealthy accounts open the connector authorization
  panel (supporting OAuth, automatic, manual with protected secret entry and
  in-memory cleanup on dismissal, and no-sign-in modes; integration-managed
  connectors whose reconnect is unsupported render targeted reconnect cards as
  `Action unavailable`).
- **Member-wide access:** The sheet names the service and the account, and
  explains the workspace scope under the shared `Access duration` selector
  (`1 hour`, `24 hours`, `7 days`, `Always`, persisted in the approval store
  across scroll-off) until access is confirmed or recorded. Offer `Continue` if
  the current policy already allows the account.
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

## Personal banking access

Show `Personal banking access` as a
[summary card](#conversation-action-cards) with the current state and the
requested purpose (unavailable if disabled, malformed, or cross-chat). The sheet
repeats the purpose verbatim with `Read-only access · Automation runs off`.

- `Connect bank`, in the sheet, opens Mastercard Data Connect in Custom Tabs (never embedding
  credentials), refreshing status on return (`Waiting for bank connection…`
  while pending; `Connect bank` stays usable to restart abandoned visits;
  healthy accounts remain selectable while another institution needs repair).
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
[mixed form sheet](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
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
load the signed-in user's form automatically on activation. Duplicate cards
share the read and a known transcript receipt skips it. Show the delayed
skeleton during loading, `Try again` for a failed read and `Action unavailable`
for expired or mismatched requests.

- **Tool grants** show the connector and tool name, workspace scope and
  duration selector immediately. Keep the menu open and preserve the selection
  when the matching form loads. Never display arguments or account IDs.
  Enable `Allow and continue` and `Decline` only after the saved target matches.
  Only an explicit grant runs native reverification.
- **Service confirmations** take their question, context and choices from
  the authenticated response. They never grant tool access.

Save member decisions before sending the server callback to Chat. Recover
an interrupted notification with `Send saved approval to chat` or
`Send saved refusal to chat` without re-submitting the answer.

Ordinary and provider forms use these controls.

- **No fields:** `Submit` and `Decline` on the card.
- **Single required choice (`<= 4` options):** Labeled native radio rows on the
  card (`Submit` disabled until selected; submits exact chosen value).
- **Larger forms:** A [summary card](#conversation-action-cards) opens a
  [mixed form sheet](../shared/components.md#outlined-fields-forms-and-mixed-form-sheets)
  (`Decline to answer` / `Submit`, with `Cancel request` below) supporting strings, numbers, choices, checkboxes, and
  native date/date-time pickers (applying device time-zone offsets).
- `Decline` or `Decline to answer` refuses the request. `Cancel request`
  dismisses it without answering. Neither sends field values. Show
  `Response submitted`, `Follow-up rejected`, or `Follow-up revoked` on
  settlement. Preserve drafts for retry when a write fails.
- **Non-member questions and structured receipts.** Apply the
  [input status rules](#conversation-action-cards) to ordinary questions.
  Member approvals use their own verified form. Accepting or
  declining an eligible chat question (non-member with fields, excluding Google
  Workspace `decision` / `approval_choice` approvals) sends the compatible
  two-part `Okou question answer v1:` (`additional_info` + plain-text fallback)
  user message, and history renders verified `Okou question answer v1:` bubbles
  as muted question labels over medium-weight answers inside the user bubble
  (preserving selection, copy, Find, and Share fidelity).

## Options preview and confirmation

Show trusted current-chat `/options/<requestId>` payloads in an
[action card](#conversation-action-cards) (rendering malformed, oversized,
or cross-chat links outside tables as `Action unavailable`, while keeping valid
table links inline):

- **Option switcher (`options.size > 1`):** Show the active option label in the
  shared outlined selection field below the title, opening an
  [adaptive single-choice panel](../shared/components.md#switches-and-single-choices)
  through the single-overlay host with two-line radio rows displaying each
  option’s `label` and optional `description` (auto-closing and returning focus
  on selection or settlement).
- **Preview & note:** Render the active option’s Markdown inside a
  `SurfaceContainerLow` (`12dp` corners, `12dp` padding, `320dp` max height
  with vertical scroll resetting on option switch) with raw HTML kept literal
  and nested action/artifact/HTML-preview cards disabled. Highlight non-blank
  `{{template variable}}` spans outside code with `TertiaryContainer` /
  `OnTertiaryContainer` (`Medium` weight; see
  [color exceptions](../shared/foundations.md#color-exceptions)), followed by
  any optional `note` in `bodySmall` `OnSurfaceVariant`.
- **Actions, prefill, and reconciliation:** While checking uncached input
  status for the request, keep the preview visible with the `250ms` footer
  skeleton. Apply the [shared input status rules](#conversation-action-cards)
  to retries, failures and access changes. Pending cards show the
  primary filled `confirm` button first and any optional secondary outlined
  `prefill` button second (`8dp` wrapping gaps); `prefill` replaces
  `{{option}}` with the active option label and inserts/focuses the composer
  without auto-sending. Confirming submits the deterministic
  `requestId`-keyed selection message. Settled cards lock controls. Pair the
  submitted label (or `Selection submitted`) with a
  [decorative check](../shared/foundations.md#color-exceptions) in a single
  polite live region. Rejected and revoked receipts use shared follow-up
  notes. Failed writes show an `Error` live-region note and keep the chosen
  option ready for retry.
- **Confirmation message:** Show the original title above the selected label
  using the question-and-answer bubble. Keep the callback in hidden context.
  Copy, Find and Share use the visible title and answer. When a chat reopens,
  restore the confirmed preview from Web or Android receipts, including older
  text-only receipts. Preserve the original text of older messages and any
  visible text that does not match its adjacent receipt.

## Gmail attachment picker

Promote trusted current-chat `/chats/<threadId>#gmail-attachment` links (bare or
Markdown, exact `#gmail-attachment` fragment, no query string, outside tables)
in assistant replies to an [action card](#conversation-action-cards) displaying
`Add a Gmail attachment`, short guidance copy (`Choose a saved file. Review it
in chat before sending.`), and a primary filled `Choose file` button:

- Cross-thread, malformed, query-bearing, trailing-slash, untrusted-origin, and
  user-message variants stay out of native picker promotion, and
  `#gmail-attachment` never misroutes as a plain chat-jump link (keeping normal
  `/chats/<id>`, `#event-`, and `#run-` links unaffected).
- Tapping `Choose file` launches the active chat composer’s native document
  picker (`OpenMultipleDocuments`, matching the composer’s `Files` attachment
  flow). Disable `Choose file` when composer attachment picking is unavailable
  (share mode, reply share sheet, provisional/unconfirmed or read-only state,
  unloaded draft journal, missing attachment service, or an active picker/camera
  session).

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
  (falling back to Custom Tabs) when upgrades are available. Trusted
  `/?settings=billing&billingView=plans` links
  with a valid UUID `presentationPaywallRun` parameter promote to the same card
  preserving their destination URL and keep `Compare plans` available on
  `limited-free-1` workspaces (while absent or malformed values follow standard
  plan-card availability).
- **Link Wallet cards (consent, spend approval, hosted verification):** Show
  the `250ms` static skeleton (`Checking request…`) before first status, open
  the provider link in Custom Tabs (`Open Link` for fallback/hosted actions),
  and recheck on return or wallet updates. On uncached read error show
  `Couldn’t check authorization.` while keeping the link reachable (disabling
  `Open Link` with `Checking request…` while refreshing). Distinguish pending
  from `Approved. Waiting to continue.` and require explicit `Continue` for the
  post-consent follow-up.

## Verification

- Verify a saved workflow next to another workflow, an artifact card or a
  text confirmation. Check the card and toolbar gaps, text selection on a
  step, read-only share previews and the reading position when opening and
  closing Share conversation. At the start of a long chat, verify that the
  first card returns to the same position when the composer reappears.
- Verify streaming bare URL boundaries, table inline link preservation,
  `Action unavailable` cards (including retired Desktop Shell / Computer Use
  links), and cold-start skeleton placeholders on cached history.
- With an Options picker or question form open, check that temporary failures
  preserve input and announce the failure. Losing access closes the panel.
  Confirm that a later failed refresh leaves the card locked and restoring
  access starts with fresh input.
- Verify a single grant and a mixed batch when the last online connection
  drops and reconnects during review. Check that an unknown connection does
  not count as offline and completed receipts stay settled.
- Verify Cloud Browser preview statuses/aspect ratio, Remote device unified Mac
  vs. per-service grants, builtin and custom connector auth modes & exclusive
  overlay locking, firewall batch review, banking selection/revocation, Cloud
  Browser input color/file/secure fields, MCP inline vs. sheet forms,
  non-member input-status reconciliation, structured `Okou question answer v1:`
  Q&A user bubbles, and native member confirmation (automatic loading,
  reverification, saved decision recovery), Options switcher/preview/`{{variable}}`
  highlighting/prefill/reconciliation, Gmail attachment picker recognition, link
  non-interference, composer picker launch, and disabled states, presentation
  paywall upgrade link classification and tier availability, Codex
  idempotent reset, and Link Wallet consent continuation.
- Verify error vs. supporting color roles, passive chat-history follow-up
  settlement, and wrapping/reachability across light/dark, compact height, and
  `320dp` at `200%` font scale.

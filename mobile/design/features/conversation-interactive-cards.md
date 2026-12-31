# Conversation interactive cards

Use the [action card and approval sheet](conversation-cards.md#conversation-action-cards)
for non-approval interactive previews, browser/MCP forms, Options cards, and
attachment pickers from the active chat. Verify the request, account, and
current access before enabling submission. Refresh visible status on return and
when permissions change. See [follow-ups](conversation-cards.md#follow-ups)
for inputs delivered by the app. For authorization, access grants, Gmail
triggers or files and billing handoffs, follow
[Conversation approvals](conversation-approvals.md#review-from-a-chat-link).

## Cloud Browser session preview

Turn trusted session links outside tables into a `Cloud Browser` card with a
`globe`. Refresh on return and session changes. Showing a preview never opens a
viewer, extends the session, or resumes a run.

- **Android** previews the current chat's session up to `480dp` wide. Use
  `Live · Open viewer`, `Stopped`, `Authorization required`, `Loading browser
  details…` or `Couldn’t load browser details.` Show the heading alone without a
  screenshot. Otherwise keep a fixed `16:10` frame and leave the picture visible
  until its replacement loads, including after link expiry. Fade new pictures
  with `press` timing. Show cached or unchanged pictures immediately. A missing
  picture leaves status intact. Open the
  [in-app browser](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  on tap.
- **iOS** opens a summary sheet for a trusted session on the configured site.
  Show session name, status, idle expiry and `Open on Web`. Use `Loading
  session…`, `Updating browser…` or `Check browser status` while checking. Offer
  `Extend lease` and `Open live view` for `Live · Open viewer`, `Resume browser`
  for `Stopped · Resume` and `Check status` otherwise. Distinguish
  `Authorization required` and `Session unavailable`. Refresh after returning
  from Safari.

## Cloud Browser input requests

Show the request title, state, website origin and reason. Verify the page and
warn if it changed. `Fill & return` fills live controls without submitting the
site form or echoing secrets in chat. Distinguish waiting, `Applying`, applied,
cancelled, changed page, uncertain, expired and unavailable states. Offer
`Check status` while applying or uncertain and `Continue` for a missing
follow-up.

Support text, username, email, protected passwords and one-time codes, numbers,
dates, single and multiple selections, radio buttons, checkboxes, range and
color. Respect disabled choices. Show errors beside fields or offer a fresh
check after site rejection.

- **Android** uses a [mixed form](../shared/components.md#mixed-form-sheets) while
  waiting, with pinned `Cancel request` and `Fill & return`. Otherwise show the
  summary sheet. Protect sensitive entry from screenshots, allow temporary
  reveal and clear it on close. Accept leading decimals, date and time via
  picker or text, and hex colors with matching `24dp` outlined presets and
  high-contrast `18dp` checks. For files offer `Keep`, `Choose files` and
  `Clear` with allowed types and sizes. An ineligible file rejects the whole new
  selection with an error and leaves prior files intact.
- **iOS** falls back to `Browser input` for the title. Show `Checking browser
  page…` on entry, `Cancel`, `Fill & return` and `Open on Web`. For a file field
  show `File inputs can be completed by opening this request on Web.` with
  `Done` in place of native submission and cancellation.

## MCP form elicitation requests

For a tool form reached through a [chat approval](conversation-approvals.md#review-from-a-chat-link),
`Review` opens the verified form on the web. The server records the response
and queues the result. [One-time Google Workspace operations](conversation-approvals.md#one-time-workspace-operations)
have their own confirmation and receipt. Ordinary chat questions use the
inline or sheet controls below.

Show the supplied title, source and message. Load the signed-in member's form on
entry unless the chat already records the answer. Expired or mismatched requests
are unavailable. Keep drafts editable after a failed write. For enabled,
verified Google Workspace permission requests, see
[Google approvals](conversation-approvals.md#google-approvals).

| Request | Interaction |
| --- | --- |
| Tool permission | Ask `Allow “<action>” in <app>?` with tool, connector, workspace scope and duration. Hide private arguments and account identifiers. Enable `Allow and continue` and `Don't allow` only for the verified target. Only an explicit grant can prompt identity verification. |
| Service confirmation | Show the verified question, context and choices. A reply grants no tool access. |
| No fields | Inline `Submit` and decline or cancel actions. |
| One required choice with up to four options | Inline choices. Android disables Submit until answered. On iOS validate on Submit with `This field is required.` |
| Larger form | Open the [mixed form sheet](../shared/components.md#mixed-form-sheets) for submission, decline or skip. |
| Ordinary chat question | Show muted questions above Medium answers in the user bubble. Preserve a readable plain-text answer when needed. |

### Chat questions and form controls

Follow [input status](conversation-cards.md#loading-and-status) for ordinary
questions. Keep the latest unanswered question accessible even when earlier work
is collapsed. Show `Response submitted` or the recorded follow-up outcome when
settled.

- **Android** uses native date and time pickers in the device time zone. Offer
  `Decline to answer` and `Submit` with `Cancel request` below, or `Decline` on
  a fieldless card. Use muted `Couldn’t load this request.` after failed
  loading. Keep button labels steady and show sheet progress in the status row.
  Sheet `Cancel` closes without deciding.
- **iOS** offers `Skip` for questions, `Decline to answer` and `Cancel request`
  for other forms, `Clear selection` for optional single choices and `Check
  status` on uncertain or failed reads. Show formatted date (`YYYY-MM-DD`),
  date-time (`YYYY-MM-DDTHH:MM:SSZ`), email and URL inputs.

When interactive chat forms are enabled, offer a labeled single-line write-in
below radio, dropdown or checkbox choices on ordinary questions only. For single
choice, typing a nonblank answer clears the preset and vice versa. For multiple
choice append one distinct trimmed answer, recognizing exact option labels and
respecting limits. Ignore blank input. Preserve edits on failure and restore an
empty field with choices after access returns.

Use `Clear` to remove just one optional radio or dropdown answer. If all
questions are optional and the valid form is blank, show `Skip all` in the space
reserved for Submit. Skip sends no values. Submit includes only supplied
answers. Show `Skipped` on unanswered items.

## Options preview and confirmation

Show a trusted current-chat request or, with interactive forms enabled, a
complete top-level `okou-options` block in an assistant reply as an inline card.
Hide unfinished blocks during streaming, including from Copy and Find. Keep
disabled, malformed or nested examples as code. Treat oversized or invalid
request links as [unavailable actions](conversation-cards.md#unavailable-actions).

- For multiple choices place the active label in an outlined field below the
  title. Open a
  [single-choice panel](../shared/components.md#switches-and-single-choices)
  with two-line radio rows for labels and optional descriptions. Close and
  return focus on selection or settlement. Keep each occurrence independent.
- Show the active Markdown preview on `FieldFill` with `8` corners and `12`
  padding. Scroll within `320` height, returning to the top on a switch. Keep
  HTML literal and nested actions, artifacts and previews inactive. Highlight
  nonblank `{{template variable}}` spans outside code in `TertiaryContainer` /
  `OnTertiaryContainer` Medium on `FieldFill`. Follow with the optional muted
  `bodySmall` note.
- Keep the preview visible during
  [status checks](conversation-cards.md#loading-and-status) with a delayed
  footer skeleton. Place filled confirmation first and optional tonal prefill
  second, wrapping with `8` gaps. Prefill inserts the active label in the
  template and focuses the draft without sending.
- Confirm sends the selection. Lock answered controls and politely announce the
  submitted label or `Selection submitted` in `OnSurfaceVariant` beside a
  decorative `16` `OnSurfaceVariant` check. Announce write errors in `Error` and
  retain the choice for retry. Restore recorded selections on reopening,
  including text-only answers. Never restore a rejected or revoked choice or
  hide unrelated text.
- Show the title above the answer in the confirmation bubble. Copy, Find, and
  the local read-only share selection preview use the currently visible text in
  order, including the active label, preview, link text, and note, omitting
  hidden destinations, inactive choices, and internal data (the published
  [share snapshot](sharing.md#snapshot-content) itself still includes the whole
  message with all original choices). Unavailable cards and placeholders
  contribute no text. Refresh Find after changes. On empty copy report failure
  without replacing the clipboard. Text operations never activate the card.

## Gmail attachment picker

Keep file selection independent of approval. For a trusted picker link in an
assistant reply for this chat outside tables, show `Add a Gmail attachment`,
`Choose a saved file. Review it in chat before sending.` and filled `Choose
file`. Exclude malformed or query-bearing links. Use the composer's
[multi-file picker](drafts-and-delivery.md#attachments). Disable it during
sharing, unconfirmed or read-only states, draft loading, picker unavailability
and active camera or picker sessions.

## Verification

- Check Cloud Browser session previews and input forms through refresh, a
  changed page, and a rejected file; verify filling leaves the site form
  unsubmitted and secrets out of chat.
- Compare a tool permission form, service confirmation, and optional chat
  question with write-in answers and `Skip all`, including delivery failure with
  large text.
- Switch Options, prefill, and confirm; verify Copy, Find, and local share
  preview use the visible choice while the published share snapshot retains all
  original choices.
- Verify the Gmail attachment picker stays disabled during sharing, read-only,
  and active picker states and uses the composer multi-file picker.
- Check both themes, keyboard focus, and reachable pinned actions in a short
  window.

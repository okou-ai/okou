# Conversation approvals

Use the [action card and approval sheet](conversation-cards.md#conversation-action-cards)
for requests from the active chat. Verify the request, account and current
access before enabling a decision. Refresh visible status on return and when
permissions change. Refer to [follow-ups](conversation-cards.md#follow-ups)
for confirmed decisions with missing chat messages.

## Cloud Browser

### Cloud Browser session preview

Turn trusted session links outside tables into a `Cloud Browser` card with a
`globe`. Refresh on return and session changes. Showing a preview never opens
a viewer, extends the session or resumes a run.

- **Android** previews the current chat's session up to `480dp` wide. Use
  `Live · Open viewer`, `Stopped`, `Authorization required`, `Loading browser
  details…` or `Couldn’t load browser details.` Show the heading alone without
  a screenshot. Otherwise keep a fixed `16:10` frame and leave the picture
  visible until its replacement loads, including after link expiry. Fade new
  pictures with `press` timing. Show cached or unchanged pictures immediately.
  A missing picture leaves status intact. Open the [in-app browser](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  on tap.
- **iOS** opens a summary sheet for a trusted session on the configured site.
  Show session name, status, idle expiry and `Open on Web`. Use `Loading session…`,
  `Updating browser…` or `Check browser status` while checking. Offer `Extend
  lease` and `Open live view` for `Live · Open viewer`, `Resume browser` for
  `Stopped · Resume` and `Check status` otherwise. Distinguish `Authorization
  required` and `Session unavailable`. Refresh after returning from Safari.

### Cloud Browser authorization

Verify the source chat before enabling approval. On Android offer `Allow Cloud
Browser` and `Cancel request`. On iOS use `Authorize` in the summary sheet,
then `Done`. For approved access with a missing continuation, offer `Continue`
or `Continue task`.

### Cloud Browser input requests

Show the request title, state, website origin and reason. Verify the page and
warn if it changed. `Fill & return` fills live controls without submitting
the site form or echoing secrets in chat. Distinguish waiting, `Applying`,
applied, cancelled, changed page, uncertain, expired and unavailable states.
Offer `Check status` while applying or uncertain and `Continue` for a missing
follow-up.

Support text, username, email, protected passwords and one-time codes, numbers,
dates, single and multiple selections, radio buttons, checkboxes, range and
color. Respect disabled choices. Show errors beside fields or offer a fresh
check after site rejection.

- **Android** uses a [mixed form](../shared/components.md#mixed-form-sheets)
  while waiting, with pinned `Cancel request` and `Fill & return`. Otherwise
  show the summary sheet. Protect sensitive entry from screenshots, allow
  temporary reveal and clear it on close. Accept leading decimals, date and
  time via picker or text, and hex colors with matching `24dp` outlined
  presets and high-contrast `18dp` checks. For files offer `Keep`, `Choose
  files` and `Clear` with allowed types and sizes. An ineligible file rejects
  the whole new selection with an error and leaves prior files intact.
- **iOS** falls back to `Browser input` for the title. Show `Checking browser
  page…` on entry, `Cancel`, `Fill & return` and `Open on Web`. For a file
  field show `File inputs can be completed by opening this request on Web.`
  with `Done` in place of native submission and cancellation.

## Remote device access

Identify the computer on the `Remote device access` card (`monitor`), or give
device and permission counts. Show each scope and full reason. Scopes include
`Run commands`, `Access files`, `Forward any reachable TCP port`, `Remote
desktop`, `Resources` and unified Mac access. In batches group by device and
identify permissions already allowed.

- Show only permitted `Access duration` or `Allow for` choices from `1 hour`,
  `24 hours`, `7 days`, `14 days`, `30 days` and `Always`. Use one selector
  per request. Offer `Allow` and `Cancel`, then `Continue` when a follow-up
  remains or `Done`. Restore review if access expires or policy reopens.
- For missing devices, unsupported or denied scopes, mismatched policy,
  invalid requests or retired links use [unavailable actions](conversation-cards.md#unavailable-actions).
- **Android** disables opening until the device list loads. Show `Allow for
  1 hour` and `Cancel request` without a picker when only one hour is allowed.
  Keep `Allowing access…` through confirmation, then `Access allowed` or the
  requested follow-up. Add `Couldn’t check this request.` below an existing
  outcome on failed refresh. Return focus to the card on close.
  `Allow` confirms the displayed computer, permissions and selected duration.
  For a batch, the duration must work for every permission still awaiting
  approval. If the choice becomes invalid during identity verification,
  show the current options and require a new confirmation. If someone
  already granted access, offer `Continue` when applicable.
- **iOS** explains `Allow across your chats.` Offer `Retry` for read failure
  and show `This device is unavailable.` for a missing device. Use `Device
  access granted` and `Continue task` when appropriate.

For an owned computer with desktop connections all confirmed offline, keep
the request reviewable with a disabled `Offline` action. Mark affected batch
items and disable the entire grant until reconnect. Shared computers, missing
connections and unknown presence keep their normal eligibility.

## Connector and permission requests

### Connect or reconnect

Name the built-in or custom connector and account. Use `Connect account`,
`Reconnect` with `Reconnect required`, or `Continue`. A healthy default or
managed integration can continue directly or show `Connected` without a
follow-up. Unsupported managed reconnections are unavailable.

Use [connector authorization](connectors.md#authorization) and reopen any
unfinished review on tap. Connecting alone opens the panel. Keep explicit
reconnection tied to the requested account. Clear secret fields on dismissal.
On iOS use `link` and open provider sign-in in the default browser or a
supported native app.

Continue or retry only for the same verified, healthy account or managed
integration. If the default changes, show the new account and wait for a
decision. A failed check blocks continuation. On access loss remove account
details and form fields immediately. Keep only controls to finish or cancel
pending verification. Restored access requires a fresh action.

### Member access and firewall permissions

For member access identify service, account and workspace scope. Offer
`Continue` if already allowed. For [firewall permissions](connectors.md#firewall-permissions)
show connector, permission, requested decision and any method, path and reason.
A batch names service and permission counts. A malformed item makes the whole
batch unavailable. Close review if a connector disappears.

- Offer `1 hour`, `24 hours`, `7 days` or `Always` for grants. Hide duration
  for denials. Show local expiry. Let the user change duration until the first
  group saves. Preserve successful groups on partial failure. Disable
  confirmation while checking policy. On Android use a `244dp` anchored menu,
  stacking the value below its label in tight layouts.
- Use `Allow` or `Deny` for a single item and `Allow` for a batch. Save only
  outstanding changes. If requested, send the follow-up once all decisions
  are in effect. When already satisfied or after delivery failure, `Continue`
  checks access and sends only the message. Require fresh review on revocation
  or expiry. Never continue on a failed check.
- Without a follow-up show `Request saved` after saving, or `Already allowed`
  / `Already denied` with `Done` for an existing match.
- On iOS use `shield-check` and `<connector> permissions` with `Allow
  <permission>` or `Deny <permission>`. For batches show `Permissions requested`
  and `N services · M permissions`. Distinguish `Checking permissions…`,
  `Saving permissions…`, `Continuing chat…`, `Permissions allowed · Continue chat`,
  `Permissions allowed · Chat continued` and `Check permission status`.
  In the sheet report `Permissions allowed · Your chat has continued.` or
  `Permissions allowed · Chat not continued` with any error.

## Personal banking access

Show `Banking access` (`building-2`) with the current state and requested
purpose. Repeat the exact purpose in review. Keep disabled, invalid or
cross-chat requests unavailable. On Google Play installs, keep valid banking
links inline with their label and destination and open them without a sheet.

1. `Connect bank account` opens Mastercard Data Connect in Custom Tabs on
   Android or Safari on iOS. Keep credentials with the provider. Refresh on
   return. Show `Waiting for bank connection to finish…` and allow restarting
   abandoned visits. Identify institutions needing repair while leaving
   healthy accounts selectable.
2. Start with no accounts checked unless an active grant covers them.
   Preselect only healthy accounts in that grant. Preserve edits on refresh,
   drop removed accounts and leave new ones unchecked. Offer `Duration`
   choices `1 hour`, `24 hours`, `7 days` (default) and `30 days`.
3. Disable `Allow selected accounts` until at least one healthy account is
   selected. Grant access only to the chosen accounts. Keep edits on failure.
   Saving access leaves the chat unchanged. Only `Continue` sends the
   follow-up after confirming a matching grant.

**Android** shows `Read-only access · Automation runs off`, then the active
count and local expiry after approval. Offer `Change` to edit the selection.
Ask `Revoke banking access?` before `Revoke access`. Keep confirmed actions
available during ordinary refresh. When access changes or the chat resyncs,
keep the summary visible but disable `Continue` and `Revoke access` until the
grant is verified, even after a failed check. Apply this to open confirmations
and keep `Cancel` available. A changed grant closes the old confirmation.
An unchanged grant still requires a tap. Clear preselected accounts and
return to selection on revocation or expiry.

**iOS** offers the card on App Store builds. Show `Purpose`, `Needs repair`
with `Repair`, `Accounts` and `View on Web`. When access matches, make the
list read-only, hide the duration picker and offer destructive `Revoke`
beside `Continue`.

## MCP form elicitation requests

Show the supplied title, source and message. Load the signed-in member's
form on entry unless the chat already records the answer. Expired or
mismatched requests are unavailable. Keep drafts editable after a failed write.

| Request | Interaction |
| --- | --- |
| Tool permission | Ask `Allow “<action>” in <app>?` with tool, connector, workspace scope and duration. Hide private arguments and account identifiers. Enable `Allow and continue` and `Don't allow` only for the verified target. Only an explicit grant can prompt identity verification. |
| Service confirmation | Show the verified question, context and choices. A reply grants no tool access. |
| No fields | Inline `Submit` and decline or cancel actions. |
| One required choice with up to four options | Inline choices. Android disables Submit until answered. On iOS validate on Submit with `This field is required.` |
| Larger form | Open the [mixed form sheet](../shared/components.md#mixed-form-sheets) for submission, decline or skip. |
| Ordinary chat question | Show muted questions above Medium answers in the user bubble. Preserve a readable plain-text answer when needed. |

### Google approvals

For enabled, verified Google Workspace requests show direct actions. Keep
ordinary questions as forms. For Gmail use the logo, a short question such as
`Allow Okou to read this thread?` and a wrapping `Gmail · account` line.
Preserve the subject and external sender warning on a single read. For complete
search results show the external count and expandable plain subjects. Keep
custom prompts, recipients, policy warnings and incomplete lists visible.

Place `Decline`, `Always` with a down chevron and `Allow once` together or
stack in tight spaces. Show Always only for persistent choices. Offer exactly
the supplied scopes, distinguishing a single email from all conversations,
reading drafts from sending, and selected from unrestricted recipients.
Preserve unfamiliar labels. Expanding details or opening a menu grants
nothing. Submit only the selected decision.

Keep the summary and progress on the chosen button through delivery. When a
member decision is saved but missing from chat, including after a decision
elsewhere, replace the choices with `Tell Okou I approved` or `Tell Okou I
declined`. Show `Sending…` on that action until delivery and then remove it.
Keep internal commands hidden.

### Chat questions and form controls

Follow [input status](conversation-cards.md#loading-and-status) for ordinary
questions. Keep the latest unanswered question accessible even when earlier
work is collapsed. Show `Response submitted` or the recorded follow-up outcome
when settled.

- **Android** uses native date and time pickers in the device time zone.
  Offer `Decline to answer` and `Submit` with `Cancel request` below, or
  `Decline` on a fieldless card. Use muted `Couldn’t load this request.`
  after failed loading. Keep button labels steady and show sheet progress in
  the status row. Sheet `Cancel` closes without deciding.
- **iOS** offers `Skip` for questions, `Decline to answer` and `Cancel request`
  for other forms, `Clear selection` for optional single choices and `Check
  status` on uncertain or failed reads. Show formatted date (`YYYY-MM-DD`),
  date-time (`YYYY-MM-DDTHH:MM:SSZ`), email and URL inputs.

When interactive chat forms are enabled, offer a labeled single-line write-in
below radio, dropdown or checkbox choices on ordinary questions only. For
single choice, typing a nonblank answer clears the preset and vice versa.
For multiple choice append one distinct trimmed answer, recognizing exact
option labels and respecting limits. Ignore blank input. Preserve edits on
failure and restore an empty field with choices after access returns.

Use `Clear` to remove just one optional radio or dropdown answer. If all
questions are optional and the valid form is blank, show `Skip all` in the
space reserved for Submit. Skip sends no values. Submit includes only supplied
answers. Show `Skipped` on unanswered items.

## Options preview and confirmation

Show a trusted current-chat request or, with interactive forms enabled, a
complete top-level `okou-options` block in an assistant reply as an inline
card. Hide unfinished blocks during streaming, including from Copy and Find.
Keep disabled, malformed or nested examples as code. Treat oversized or
invalid request links as [unavailable actions](conversation-cards.md#unavailable-actions).

- For multiple choices place the active label in an outlined field below the
  title. Open a [single-choice panel](../shared/components.md#switches-and-single-choices)
  with two-line radio rows for labels and optional descriptions. Close and
  return focus on selection or settlement. Keep each occurrence independent.
- Show the active Markdown preview on `FieldFill` with `8` corners and `12`
  padding. Scroll within `320` height, returning to the top on a switch. Keep
  HTML literal and nested actions, artifacts and previews inactive. Highlight
  nonblank `{{template variable}}` spans outside code in `TertiaryContainer` /
  `OnTertiaryContainer` Medium on `FieldFill`. Follow with
  the optional muted `bodySmall` note.
- Keep the preview visible during [status checks](conversation-cards.md#loading-and-status)
  with a delayed footer skeleton. Place filled confirmation first and optional
  tonal prefill second, wrapping with `8` gaps. Prefill inserts the active
  label in the template and focuses the draft without sending.
- Confirm sends the selection. Lock answered controls and politely announce
  the submitted label or `Selection submitted` in `OnSurfaceVariant` beside a
  decorative `16` `OnSurfaceVariant` check.
  Announce write errors in `Error` and retain the choice for retry. Restore
  recorded selections on reopening, including text-only answers. Never restore
  a rejected or revoked choice or hide unrelated text.
- Show the title above the answer in the confirmation bubble. Copy, Find and
  read-only Share use visible text in order, including active label, preview,
  link text and note. Omit hidden destinations, inactive choices and internal
  data. Unavailable cards and placeholders contribute no text. Refresh Find
  after changes. On empty copy report failure without replacing the clipboard.
  Text operations never activate the card.

## Gmail requests

For draft cards and sending email see [Mail review](mail-review.md#conversation-card-and-link-routing).
Use the [Google approval controls](#google-approvals) for Gmail read or send
permissions. Trigger creation and one-run file access each require their own
enabled review in a writable chat.

Show the inline decision only for a single standalone request in a completed
assistant reply in this chat. Exclude examples in code, quotes, lists and
tables. Check the request before enabling approval. Refresh on return, resync
and Gmail connection or access changes. Keep controls disabled during sign-in,
submission and continuation, including after dismissing an overlay. Leaving
the chat ends pending sign-in. Respect decisions made elsewhere.

### Gmail workflow triggers

Omit repeated requests and replies also asking for one-run files. Show the
saved workflow, incoming mail conditions or applied label and any required
address. Select a sole eligible mailbox. With several, show wrapping radio
rows and start unselected. On workflow or access changes keep review visible.
Disable approval until a successful check. Retain only an eligible selection
and clear it on access loss.

- Only `Create trigger` or `Connect and create trigger` authorizes creation.
  Use Gmail sign-in for new or expired connections. Opening, selecting,
  cancelling or leaving sign-in unfinished creates nothing. Preserve the
  selected account on cancellation or failure. Explain account mismatches
  and missing labels. After rejection or conflict, `Review again` refreshes
  the request and choices without submitting.
- On creation continue the source chat once. Keep `Gmail trigger created`
  in place after the chat records the result. If only creation succeeded,
  `Continue` sends the follow-up alone. For uncertain creation or a mismatched
  result require `Check status` before another approval. `Try again` recovers
  a failed read. Neither creates a trigger.

### One-run Gmail attachments

Ask `Read Gmail attachments?` with `From: <sender>`, exact filenames and
the 24-hour limit for the next run only. Show `Cancel` and `Allow once and
continue`. Android puts progress in the disabled approval button. On iOS use
a `paperclip` and `Checking request…` or `Submitting…` rows.

Only explicit approval starts Gmail connection for the indicated account.
Closing, refusing sign-in, expiry or a different account cannot resume the
chat. Create one input in the original chat without adding a composer message.
Keep `Files submitted for one run.` or `This request is closed.` in place on
return. Explain limits such as `25 MB` total. For uncertain or unavailable
results, replace approval with `Check status`. Checking never resubmits files.
On Android, reopening or resyncing the chat keeps an unconfirmed submission
pending until an explicit check or a recorded outcome.

In Android history show a wrapping filename and muted `This run only` as
static text. Exclude it from thumbnails, paging and file actions without
affecting the approval card or other attachments.

### Gmail attachment picker

Keep file selection independent of approval. For a trusted picker link in an
assistant reply for this chat outside tables, show `Add a Gmail attachment`,
`Choose a saved file. Review it in chat before sending.` and filled `Choose
file`. Exclude malformed or query-bearing links. Use the composer's
[multi-file picker](drafts-and-delivery.md#attachments). Disable it during
sharing, unconfirmed or read-only states, draft loading, picker unavailability
and active camera or picker sessions.

## Codex usage resets

Use the [subscription reset confirmation](models.md#usage-resets)
for a linked account or [failed turn](conversation.md#failed-replies-and-recovery).
Show the account, usage windows, renewal times and remaining resets. Omit
identity when neither name nor email is available. Explain ineligibility for
other providers or reconnect-required accounts. Keep the result visible.

- **Android** offers `Reset usage and continue` for an eligible failed turn.
  For uncertain results offer `Check original reset` and show `Checking the
  original request…`. Distinguish an already redeemed request. Continue only
  if no newer message superseded the turn. Otherwise show `Usage reset. Sent
  messages will continue as usual.`
- **iOS** uses `Reset · N left` in recovery. The `Reset subscription usage`
  card (`refresh-cw`) opens `Reset usage` with provider, plan, account details,
  `View on Web` and `Reset usage`, `Check status` on error or `Done`. Distinguish
  `Subscription usage window reset.`, `Nothing to reset right now.`, `No reset
  credits remaining.` and `This reset link was already redeemed.`

## Billing and Link Wallet handoffs

On Google Play installs keep plan, presentation upgrade, checkout and wallet
links in agent replies as ordinary links, preserving text and full destinations
after reopening. Omit payment cards, checks and continuation controls. Keep
system credit errors free of purchase instructions or checkout addresses,
including past failures. Retain read-only balance access. On iOS keep raw
billing details and checkout links out of system errors.

### Workspace plan

Show the current plan and refresh after billing changes or return from plan
comparison. On Android open [the in-app browser](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
when upgrades are available. Use the same card for presentation upgrades,
preserving the destination and `Compare plans on Web` on limited free
workspaces. Show `Couldn’t check the workspace plan.` after read failure.

On iOS open `Workspace plan` from `Upgrade workspace` (`coins`) or `Action
unavailable` when ineligible or the check failed. Include the balance,
`Compare plans on Web` in Safari or `Retry` on read failure.

### Link Wallet

Keep wallet connection, purchase approval and hosted verification separate.
Open the provider and check status on return or wallet updates. Require an
explicit continuation after wallet consent.

- **Android** uses Custom Tabs and `Open in Link` for hosted actions. Keep
  the link available after `Couldn’t check authorization.` Disable it during
  `Checking request…`. Distinguish pending from `Approved · Continuing` and
  offer `Continue` after consent.
- **iOS** shows `Connect Link Wallet`, `Approve purchase` or `Continue with
  Link` with `coins` and the provider hostname. Show provider, status and
  explanation in review. Use `Connect Link Wallet`, `Approve on Link` or
  `Continue on provider` in Safari, `Continue chat` after authorization and
  `Done` on completion.

## Verification

- Check session preview through refresh, a changed page and a rejected file.
  Verify filling leaves the site form unsubmitted and secrets out of chat.
- Review a batch with offline or unavailable devices and expiring permissions.
  Check that a retry preserves granted access and that withdrawing the
  selected duration requires a fresh confirmation.
- Change accounts during reconnect. Grant access to one bank account.
  Check that only this account is shared and the chat waits for `Continue`.
  Change or revoke the grant and check the available actions.
- Compare a tool grant, service question and optional form. Check scope labels,
  saved answers and delivery failure with large text.
- Switch Options, prefill and confirm. Check Copy, Find and read-only Share
  against the visible choice.
- Check Gmail mailbox selection, cancellation and uncertain results. Confirm
  one-run files stay separate from ordinary uploads.
- Check a reset after a newer message and a missing confirmation. Verify the
  account and remaining allowance.
- Check billing restrictions and return from the provider in both themes,
  with keyboard focus and reachable actions in a short window.

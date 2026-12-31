# Conversation approvals

Use the [action card and approval sheet](conversation-cards.md#conversation-action-cards)
for permission, authorization, and external billing requests from the active
chat. Verify the request, account, and current access before enabling a
decision. Refresh visible status on return and when permissions change. Refer to
[follow-ups](conversation-cards.md#follow-ups) for confirmed decisions with
missing chat messages. For non-approval interactive cards, browser previews,
forms, Options, and attachment pickers, see
[Conversation interactive cards](conversation-interactive-cards.md); for Codex
subscription usage resets in chat recovery, see
[Usage resets](models.md#usage-resets).

For a reviewed request, show the decision with a glyph and text. Use
`circle-check` for approval or completion, `circle-x` for denial or
cancellation, and `hourglass` for expiry. In the sheet, show `Task queued` on
its own row when a follow-up is waiting, even after a denial. It describes the
next chat turn and does not confirm that the task finished.

## Cloud Browser authorization

Verify the source chat before enabling approval. On Android offer `Allow Cloud
Browser` and `Cancel request`. On iOS use `Authorize` in the summary sheet,
then `Done`. For approved access with a missing continuation, offer `Continue`
or `Continue task`. See
[Cloud Browser session preview](conversation-interactive-cards.md#cloud-browser-session-preview)
and
[Cloud Browser input requests](conversation-interactive-cards.md#cloud-browser-input-requests)
for browser previews and live form filling.

## Remote device access

Identify the computer on the `Remote device access` card (`monitor`), or give
device and permission counts. Show the full reason and each permission the user
would grant, even when the link names no specific permission. Scopes include
`Control this computer`, `Run commands`, `Access files`, `Forward any reachable
TCP port`, `Remote desktop`, `Resources` and unified Mac access. In batches
group by device and identify permissions already allowed.

- Show only permitted `Access duration` or `Allow for` choices from `1 hour`,
  `24 hours`, `7 days`, `14 days`, `30 days` and `Always`. Use one selector per
  request. Offer `Allow` and `Cancel`, then `Continue` when a follow-up remains
  or `Done`. Restore review if access expires or policy reopens.
- For missing devices, unsupported or denied scopes, mismatched policy, invalid
  requests or retired links use
  [unavailable actions](conversation-cards.md#unavailable-actions).
- **Android** disables opening until the device list loads. Show `Allow for 1
  hour` and `Cancel request` without a picker when only one hour is allowed.
  Keep `Allowing access…` through confirmation, then `Access allowed` or the
  requested follow-up. Add `Couldn’t check this request.` below an existing
  outcome on failed refresh. Return focus to the card on close. `Allow` confirms
  the displayed computer, permissions and selected duration; for a batch, the
  duration must apply to every pending permission. If verification narrows
  available choices, show current options and require fresh confirmation. If
  access is already granted, offer `Continue` when applicable.
- **iOS** explains `Allow across your chats.` Offer `Retry` for read failure and
  show `This device is unavailable.` for a missing device. Use `Device access
  granted` and `Continue task` when appropriate.

For an owned computer with desktop connections all confirmed offline, keep the
request reviewable with a disabled `Offline` action. Mark affected batch items
and disable the entire grant until reconnect. Shared computers, missing
connections and unknown presence keep their normal eligibility.

## Connector and permission requests

### Connect or reconnect

Name the built-in or custom connector and account. Use `Connect account`,
`Reconnect` with `Reconnect required`, or `Continue`. A healthy default or
managed integration can continue directly or show `Connected` without a
follow-up. Unsupported managed reconnections are unavailable.

Use [connector authorization](connectors.md#authorization) and reopen any
unfinished review on tap. Connecting alone opens the panel. Keep explicit
reconnection tied to the requested account. Clear secret fields on dismissal. On
iOS use `link` and open provider sign-in in the default browser or a supported
native app.

Continue or retry only for the same verified, healthy account or managed
integration. If the default changes, show the new account and wait for a
decision. A failed check blocks continuation. On access loss remove account
details and form fields immediately, keeping only controls to finish or cancel
pending verification. Restored access requires a fresh action.

For `connector.authorize`, show **Connect account** with **Connect** in the
standard approval card. Use the pending request verified for the current user
and workspace to identify the built-in or custom connector. Fall back to the
link glyph when its logo is unavailable. Preserve written account instructions
above the card, including standalone Markdown labels. Omit the bare URL.

Open the original `/actions/:actionId` for review. Opening it grants no access.
A default account cannot satisfy an add or reconnect request. Only a matching
provider receipt completes the action. Disable expired or unavailable requests.

### Connector permission review

When a service provides a permission description, lead with the service name
and description. Keep the original request visible for a single permission.
In grouped requests and receipts, show the exact permission key below its
description. Preserve any explanation already supplied with the request.
When a description is unavailable, keep the original wording readable and
the review usable. Keep task context separate from the scope being granted.

### Member access and firewall permissions

For member access identify service, account and workspace scope. Offer
`Continue` if already allowed. For
[firewall permissions](connectors.md#firewall-permissions) show connector,
permission, requested decision and any method, path and reason. A batch names
service and permission counts. A malformed item makes the whole batch
unavailable. Close review if a connector disappears.

- Offer `1 hour`, `24 hours`, `7 days` or `Always` for grants. Hide duration for
  denials. Show local expiry. Let the user change duration until the first group
  saves. Preserve successful groups on partial failure. Disable confirmation
  while checking policy. On Android use a `244dp` anchored menu, stacking the
  value below its label in tight layouts.
- Use `Allow` or `Deny` for a single item and `Allow` for a batch. Save only
  outstanding changes. If requested, send the follow-up once all decisions are
  in effect. When already satisfied or after delivery failure, `Continue` checks
  access and sends only the message. Require fresh review on revocation or
  expiry. Never continue on a failed check.
- Without a follow-up show `Request saved` after saving, or `Already allowed` /
  `Already denied` with `Done` for an existing match.
- On iOS use `shield-check` and `<connector> permissions` with `Allow
  <permission>` or `Deny <permission>`. For batches show `Permissions requested`
  and `N services · M permissions`. Distinguish `Checking permissions…`, `Saving
  permissions…`, `Continuing chat…`, `Permissions allowed · Continue chat`,
  `Permissions allowed · Chat continued` and `Check permission status`. In the
  sheet report `Permissions allowed · Your chat has continued.` or `Permissions
  allowed · Chat not continued` with any error.

## Personal banking access

Show `Banking access` (`building-2`) with the current state and requested
purpose. Repeat the exact purpose in review. Keep disabled, invalid or
cross-chat requests unavailable. On Google Play installs, keep valid banking
links inline with their label and destination and open them without a sheet.

1. `Connect bank account` opens Mastercard Data Connect in Custom Tabs on
   Android or Safari on iOS. Keep credentials with the provider. Refresh on
   return. Show `Waiting for bank connection to finish…` and allow restarting
   abandoned visits. Identify institutions needing repair while leaving healthy
   accounts selectable.
2. Start with no accounts checked unless an active grant covers them. Preselect
   only healthy accounts in that grant. Preserve edits on refresh, drop removed
   accounts and leave new ones unchecked. Offer `Duration` choices `1 hour`, `24
   hours`, `7 days` (default) and `30 days`.
3. Disable `Allow selected accounts` until at least one healthy account is
   selected. Grant access only to the chosen accounts. Keep edits on failure.
   Saving access leaves the chat unchanged. Only `Continue` sends the follow-up
   after confirming a matching grant.

**Android** shows `Read-only access · Automation runs off`, then the active
count and local expiry after approval. Offer `Change` to edit the selection. Ask
`Revoke banking access?` before `Revoke access`. Keep confirmed actions
available during ordinary refresh; when access changes or the chat resyncs,
disable `Continue` and `Revoke access` (while keeping `Cancel` available) until
the grant is re-verified, closing any open confirmation if the grant changed and
requiring a new tap if unchanged. While verifying access, disable
`Allow selected accounts` if any checks still come from the grant. If access
expires or is revoked elsewhere, return to selection and clear those checks
even after `Change`. Keep healthy accounts the user checked manually, including
ones they unchecked and selected again. If the user chooses `Revoke access` in
this sheet, clear all selections only after revocation succeeds. Check for
expiry again when the user saves.

**iOS** offers the card on App Store builds. Show `Purpose`, `Needs repair` with
`Repair`, `Accounts` and `View on Web`. When access matches, make the list
read-only, hide the duration picker and offer destructive `Revoke` beside
`Continue`.

## Google approvals

For enabled, verified Google Workspace requests show direct actions (keep
ordinary questions as
[MCP forms](conversation-interactive-cards.md#mcp-form-elicitation-requests)).
For Gmail use the logo, a short question such as `Allow Okou to read this
thread?` and a wrapping `Gmail · account` line. Preserve the subject and
external sender warning on a single read. For complete search results show the
external count and expandable plain subjects. Keep custom prompts, recipients,
policy warnings and incomplete lists visible.

Place `Decline`, `Always` with a down chevron and `Allow once` together or stack
in tight spaces. Show Always only for persistent choices. Offer exactly the
supplied scopes, distinguishing a single email from all conversations, reading
drafts from sending, and selected from unrestricted recipients. Preserve
unfamiliar labels. Expanding details or opening a menu grants nothing. Submit
only the selected decision.

Keep the summary and progress on the chosen button through delivery. When a
member decision is saved but missing from chat, including after a decision
elsewhere, replace the choices with `Tell Okou I approved` or `Tell Okou I
declined`. Show `Sending…` on that action until delivery and then remove it.
Keep internal commands hidden.

## Gmail requests

For draft cards and sending email see
[Mail review](mail-review.md#conversation-card-and-link-routing). Use
[Google approvals](#google-approvals) for Gmail read or send permissions; for
the non-approval file picker see
[Gmail attachment picker](conversation-interactive-cards.md#gmail-attachment-picker).
Trigger creation and one-run file access each require their own enabled review
in a writable chat.

Show the inline decision only for a single standalone request in a completed
assistant reply in this chat, excluding examples in code, quotes, lists, and
tables. Check the request before enabling approval; refresh on return, resync,
and Gmail connection or access changes. Keep controls disabled during sign-in,
submission, and continuation, including after dismissing an overlay. Leaving
the chat ends pending sign-in. Respect decisions made elsewhere.

### Gmail workflow triggers

Omit repeated requests and replies also asking for one-run files. Show the saved
workflow, incoming mail conditions or applied label and any required address.
Select a sole eligible mailbox. With several, show wrapping radio rows and start
unselected. On workflow or access changes keep review visible, disable approval
until a successful check, retain only an eligible selection, and clear it on
access loss.

- Only `Create trigger` or `Connect and create trigger` authorizes creation. Use
  Gmail sign-in for new or expired connections. Opening, selecting, cancelling
  or leaving sign-in unfinished creates nothing. Preserve the selected account
  on cancellation or failure. Explain account mismatches and missing labels.
  After rejection or conflict, `Review again` refreshes the request and choices
  without submitting.
- On creation continue the source chat once. Keep `Gmail trigger created` in
  place after the chat records the result. If only creation succeeded,
  `Continue` sends the follow-up alone. For uncertain creation or a mismatched
  result require `Check status` before another approval. `Try again` recovers a
  failed read. Neither creates a trigger.

### One-run Gmail attachments

Ask `Read Gmail attachments?` with `From: <sender>`, exact filenames and the
24-hour limit for the next run only. Show `Cancel` and `Allow once and
continue`. Android puts progress in the disabled approval button. On iOS use a
`paperclip` and `Checking request…` or `Submitting…` rows.

Only explicit approval starts Gmail connection for the indicated account.
Closing, refusing sign-in, expiry or a different account cannot resume the chat.
Create one input in the original chat without adding a composer message. Keep
`Files submitted for one run.` or `This request is closed.` in place on return.
Explain limits such as `25 MB` total. For uncertain or unavailable results,
replace approval with `Check status`; checking never resubmits files. On
Android, reopening or resyncing keeps an unconfirmed submission pending until an
explicit check or recorded outcome.

In Android history show a wrapping filename and muted `This run only` as static
text. Exclude it from thumbnails, paging and file actions without affecting the
approval card or other attachments.

## Billing and Link Wallet handoffs

Follow
[Google Play distribution rules](../shared/state-and-feedback.md#platform-compliance-and-consent-gates):
on Google Play installs keep plan, presentation upgrade, checkout, and wallet
links in agent replies as ordinary links (preserving text and full destinations
after reopening), omit payment cards, checks, and continuation controls, keep
system credit errors free of purchase instructions or checkout addresses, and
retain read-only balance access. On iOS keep raw billing details and checkout
links out of system errors.

### Workspace plan

Show the current plan and refresh after billing changes or return from plan
comparison. On Android open
[the in-app browser](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
when upgrades are available. Use the same card for presentation upgrades,
preserving the destination and `Compare plans on Web` on limited free
workspaces. Show `Couldn’t check the workspace plan.` after read failure.

On iOS open `Workspace plan` from `Upgrade workspace` (`coins`) or `Action
unavailable` when ineligible or the check failed. Include the balance, `Compare
plans on Web` in Safari or `Retry` on read failure.

### Link Wallet

Keep wallet connection, purchase approval and hosted verification separate. Open
the provider and check status on return or wallet updates. Require an explicit
continuation after wallet consent.

- **Android** uses Custom Tabs and `Open in Link` for hosted actions. Keep the
  link available after `Couldn’t check authorization.` Disable it during
  `Checking request…`. Distinguish pending from `Approved · Continuing` and
  offer `Continue` after consent.
- **iOS** shows `Connect Link Wallet`, `Approve purchase` or `Continue with
  Link` with `coins` and the provider hostname. Show provider, status and
  explanation in review. Use `Connect Link Wallet`, `Approve on Link` or
  `Continue on provider` in Safari, `Continue chat` after authorization and
  `Done` on completion.

## Verification

- Verify Cloud Browser authorization, missing-continuation `Continue`, and
  source-chat verification.
- Check the scope before allowing computer access from a link or a batch.
  Include offline or unavailable devices and expiring permissions. Verify that
  retry preserves granted access and narrower durations need fresh confirmation.
- Check single and grouped permissions with and without descriptions. Confirm
  the original scope stays visible and a queued follow-up preserves the decision.
- Change accounts during connector reconnect and verify firewall grant duration,
  revocation, and partial-failure preservation.
- Grant access to one bank account, verify only that account is shared while the
  chat waits for `Continue`, and check revocation and Google Play link behavior.
- Check Google approval scopes, Gmail mailbox selection, cancellation, uncertain
  results, and one-run attachment isolation from ordinary uploads.
- Check billing restrictions and Link Wallet return in both themes, with
  keyboard focus and reachable actions in a short window.

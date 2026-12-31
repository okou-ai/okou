# Conversation approvals

## Review from a chat link

Start with a [trusted action link](conversation-cards.md#links-and-trusted-actions).
Check the request, member, workspace and current access before enabling a
decision. For a chat-bound request, require the original chat to match.
Keep written instructions and meaningful link labels above the card. Omit
the bare address. Show the agent’s task context separately. Only the verified
request determines the account, scope and choices.

For [one-time Google Workspace operations](#one-time-workspace-operations)
and [Gmail requests](#gmail-requests), verify the exact link on its own
line in the completed reply from the run that requested access. Accept
a bare link or the destination of a standalone Markdown link. Keep
examples in code, quotes, lists and tables out of review.

For a pending request on Android or iOS, use the first matching path below.
Apply [distribution restrictions](#billing-and-link-wallet-handoffs) before
offering financial controls. The iOS labels in the feature sections apply
only within the corresponding dedicated reviews. They never add choices
to a verified chat request.

1. **Mail or account authorization.** A verified draft or batch uses the
   [mail card](mail-review.md#conversation-card-and-link-routing). A request
   to confirm a connector account and its scopes uses the dedicated
   [Connect entry](#connect-or-reconnect).
2. **Inline decision.** Show `Details` and `Allow` only when the request
   offers native approval, requires no further review and has no groups or
   unresolved error. `Allow` approves directly. `Details` opens the sheet.
3. **Review in chat.** For other native decisions, open the
   [approval sheet](conversation-cards.md#approval-sheet) before confirmation.
   Show the full reason and scope. Keep group headings and counts visible.
   Let users expand each group, reveal all items in a shortened list and
   return to the preview. Offer `Deny` only when supplied.
4. **Review on the web.** If the sheet offers no native approval, show
   the verified details and `Review`. Open the original request through
   the chat’s [browser](../shared/layout-and-navigation.md#external-links).
   The destination verifies the request again and handles its own selections,
   sign-in and confirmation.

Opening, expanding, selecting, returning or dismissing never answers a request.
For a timed grant, put the selected duration on the confirming button. Use the
first offered duration initially and a menu only for multiple choices.
Changing the duration updates the label without granting access. Only an
explicit grant of remote access, connector account access or connector
permissions can trigger [native verification](workspace.md#sensitive-actions)
in this sheet. Cancelling verification grants nothing. Recheck the displayed
request at submission. If the target, scope or available durations change,
show the revised request and require fresh confirmation.

### Decisions and receipts

Show the recorded result wherever the same request appears. A resolved or
expired request is read-only. Keep the reviewed scope, decision time, duration
and expiry where known. A receipt records what happened at the time. It
cannot establish that access is still valid.

For a reviewed request, show the decision with a glyph and text. Use
`circle-check` for approval or completion, `circle-x` for denial or
cancellation, and `hourglass` for expiry.

Only the server queues a continuation for these actions in the original
chat. Once confirmed, append `Task queued` to the card status, even after
a denial (`Denied · Task queued`). Show it on its own row in the sheet.
It describes the next chat turn and does not confirm that the task finished.
See [follow-ups](conversation-cards.md#follow-ups) for the separate inputs
the app can retry.

## Cloud Browser authorization

Grant Cloud Browser access only for the verified chat. A simple request can
use inline approval. With extra groups, review the details first. Approval
queues the task in the source chat. On iOS use `Authorize` and then `Done`
in the browser summary. Keep
[session previews](conversation-interactive-cards.md#cloud-browser-session-preview)
and [filling a live form](conversation-interactive-cards.md#cloud-browser-input-requests)
separate from permission to browse.

## Remote device access

Always review the computers, reasons and capabilities before granting access
[across chats](computers.md#agent-access-policy). Group capabilities that
apply to the same devices. Identify each target of a request to run commands,
read and write files, control the desktop, view system usage or forward
network traffic. Show a shared reason once and distinct reasons with their
targets. Distinguish computers with the same name and identify access
already granted.

- Use one permitted duration for the request, from `1 hour`, `24 hours`,
  `7 days`, `14 days`, `30 days` and `Always`. Even a single
  `Allow for 1 hour` requires review. If policy narrows, confirm again even
  when the selected duration is still available.
- Keep missing devices and unsupported or blocked scopes
  [unavailable](conversation-cards.md#unavailable-actions). When all desktop
  connections of an owned computer are confirmed offline before submission,
  keep review available, mark affected items `Offline` and disable the whole
  grant until reconnection. Shared computers, missing connections and unknown
  presence retain their normal eligibility.
- Devices can go offline during approval. Show the actual result for each
  device. Distinguish `Offline · skipped` from `Access granted`. Approval
  in a chat queues the task even when the receipt says
  `All devices offline · No access granted`. If individual results were
  never recorded, say so.

On iOS explain `Allow across your chats.` Offer `Retry` for read failure and
show `This device is unavailable.` for a missing device. Reserve
`Device access granted` for confirmed access and `Continue task` for a
separate, explicitly offered continuation.

## Connector and permission requests

### Connect or reconnect

For account authorization, show `Connect account` with `Connect` and the
verified built-in or custom connector. Use the link glyph if its logo is
unavailable. `Connect` opens the original confirmation page to check the
account and requested scopes. Only a matching provider receipt completes
authorization. The confirmation page does not send a chat message.

A request to add or reconnect an account goes through `Review` to the
connector’s web sign-in. Keep reconnection tied to the named account. A
healthy default cannot satisfy a request to add or repair an account. If the
target changes, stop and ask for a new decision. When the request includes
a continuation, the server queues it after verifying the connection.
Returning from sign-in alone leaves the result unconfirmed.

Keep [connector setup](connectors.md#authorization) and
[mail reconnection](mail-review.md#send-discard-and-reconnect) in their own
panels. Clear secret fields on dismissal and protected details on access loss.
On iOS use `link` and open provider sign-in in the default browser or a
supported native app.

### Connector permission review

When a service provides a permission description, lead with the service name
and description. Keep the original request visible for a single permission.
In grouped requests and receipts, show the exact permission key below its
description. Preserve any explanation already supplied with the request.
When a description is unavailable, keep the original wording readable and
the review usable. Keep task context separate from the scope being granted.

### Member access and firewall permissions

Review grants in the native sheet. Account access covers the named account
across chats in the workspace. Choosing which account to use remains a
separate step. For [firewall permissions](connectors.md#firewall-permissions),
show the service, requested operations, warnings and reasons. Each permission
applies across chats and accounts for that service.

Group a batch by service and show the service and permission counts. Use one
decision and one duration for the whole request. Keep confirmation disabled
while checking policy. A malformed item makes the batch unavailable. Close
review if the connector disappears.

Offer only the supplied grant durations from `1 hour`, `24 hours`, `7 days`
and `Always`. Approval grants outstanding access and preserves the original
expiry of existing grants. `Deny` declines the request without changing
existing permissions. Show retained grants and the expiry of new grants when
known. The server queues a continuation only if requested and approved.

For the iOS permission summary use `shield-check` and
`<connector> permissions` with `Allow <permission>` or `Deny <permission>`.
For batches show `Permissions requested` and `N services · M permissions`.
Distinguish `Checking permissions…`, `Saving permissions…`, `Continuing chat…`
and `Check permission status`. Reserve `Permissions allowed · Continue chat`
for a separate continuation offered by the feature. On confirmed delivery
show `Permissions allowed · Chat continued` and, in the sheet, `Permissions
allowed · Your chat has continued.` Keep `Permissions allowed · Chat not
continued` with any delivery error.

## Personal banking access

On Android website APK and debug builds show `Review read-only bank access`
with the exact purpose. `Review` opens the original banking page. Account
selection, `Change`, revocation and `Continue` belong to that page. Apply the
[Google Play restrictions](#billing-and-link-wallet-handoffs) on Play builds.

1. On the web, `Connect a bank` opens Mastercard Data Connect. Keep credentials
   with the provider. Refresh on return. Identify institutions needing repair
   and leave healthy accounts selectable. Access is read-only and excludes
   automation runs.
2. Preselect only healthy accounts in an active grant. Preserve valid edits
   on refresh and leave new accounts unchecked. Offer `1 hour`, `24 hours`,
   `7 days` (default) and `30 days`. Enable `Grant access` only for a
   nonempty selection of healthy accounts. Complete any required identity
   verification on the web. Grant access only to the selected accounts.
3. Saving the selection leaves the chat waiting. Show the active account count
   and expiry. Confirm `Revoke` before removing access. Recheck changed,
   expired or revoked grants before proceeding. Only an explicit `Continue`
   on the web asks the server to queue the original task. The server checks
   that the bank connection is active and the same member has an active
   grant in this workspace. The grant must have been saved since the request,
   cover the same purpose and include at least one account. On return show
   the recorded result and queue status.

**iOS** offers the card on App Store builds. In the dedicated banking review,
show `Purpose`, `Needs repair` with `Repair`, `Accounts` and `View on Web`.
Open Mastercard Data Connect in Safari. When access matches, make the list
read-only, hide the duration picker and offer destructive `Revoke` beside
`Continue`.

## Google approvals

### One-time Workspace operations

For a single operation such as restoring a file from Drive trash, `Review`
opens the original web request. Show the Google account, operation, targets
and warnings. `Allow` authorizes that operation once. If sign-in is needed,
explain before `Connect and allow` that completing sign-in with the matching
account also runs the operation. Cancelling sign-in leaves the request
pending. `Deny` ends the request without continuing the chat.

`Approved` alone does not confirm that Google completed the operation.
Only after Google confirms success can the server queue the result for
the original task. If the outcome is unclear, check Google and never
repeat the request from the card.

### Tool permission forms

For a Google Workspace permission request, `Review` opens the verified form
on the web. Show the account, requested operation, recipients and policy
warnings before confirmation. For Gmail use the logo and a short question
such as `Allow Okou to read this conversation?` Preserve the subject and
external sender warning on a single read. For complete search results show
the external count and expandable subjects. Keep incomplete lists visible.

Offer only the supplied choices. Keep `Decline` and `Allow once` reachable
in tight spaces. Show persistent choices only when available. Distinguish
individual messages from conversations, reading drafts from sending, and
selected recipients from all recipients. Preserve unfamiliar labels.
Expanding details or opening a menu grants nothing. Submit only the selected
decision and keep progress on that choice. The server records the answer
and can continue the task even after a refusal.

For ordinary questions see
[interactive forms](conversation-interactive-cards.md#mcp-form-elicitation-requests).
For a decision while sending or discarding a reviewed draft, stay in
[Mail review](mail-review.md#google-approval).

## Gmail requests

A recurring trigger and one-run file access require separate, enabled
requests in a writable chat. Check the [original link](#review-from-a-chat-link)
and recheck on return, resync and changes to Gmail access.

Show the verified summary in chat. `Review` opens the corresponding web
page. Neither opening the page nor choosing a mailbox grants access.
Disable repeat submissions during sign-in and confirmation. If sign-in is
cancelled or the account differs, leave the request unconfirmed. On an
uncertain result, check the original request before offering another
decision. Respect a result recorded elsewhere.

### Gmail workflow triggers

Show the recurring rule, including the incoming mail conditions or applied
label and any required address. On the web, review the saved workflow and
inbox. An unfiltered new-message rule matches every incoming message. Use
the sole eligible mailbox or require a choice among several. Never replace
a requested address with the default. Recheck changed access and explain
missing labels or account mismatches.

Confirm on the web with `Watch this inbox` or `Connect and watch`.
After verifying the watch, the server records the workflow and mailbox
and queues one update in the original chat. Show that receipt on return.
Future matches start separate runs.

### One-run Gmail attachments

Show the verified sender and exact filenames in the sheet. Expanding the
file group never fetches files. On the web, `Allow once and continue` covers
only these files from the indicated account. Explain the `25 MB` total limit.
The server checks the account, sender and files, then queues one input in
the original chat. Only the next run can use the private copies, for up to
24 hours. Checking status never submits files.

On Android keep uncertain submissions pending until checked or confirmed.
In history show a wrapping filename and muted `This run only` as static
text. Exclude it from thumbnails, paging and file actions. Keep other
attachments and the [Gmail attachment picker](conversation-interactive-cards.md#gmail-attachment-picker)
independent. For iOS attachment review use `paperclip` with
`Checking request…` or `Submitting…` rows.

## Subscription reset in chat

Review `Reset Codex usage?` in the sheet. Show the eligible account where
disclosed, available usage windows and renewals, remaining reset credits
and any next expiry. Explain that redemption is irreversible and costs
one credit. Only `Use 1 reset credit` confirms. `Deny` spends nothing.

Read the result for that request. Approval can still be awaiting provider
confirmation. Distinguish a reset from no credit, nothing to reset or an
already redeemed credit. Never spend another credit to check. This action
does not continue the chat. [Subscriptions and failed-reply recovery](models.md#usage-resets)
have their own confirmation and recovery steps.

## Billing and Link Wallet handoffs

Apply [distribution and consent rules](../shared/state-and-feedback.md#platform-compliance-and-consent-gates).
On Google Play builds keep valid bank, plan, presentation upgrade, checkout
and wallet links in agent replies as ordinary links. Preserve their labels
and full destinations on reopening. Once identified, offer no native
financial review, payment checks or continuation controls. Keep credit
errors free of purchase instructions and checkout addresses. Retain
read-only balance access. On iOS keep raw billing details and checkout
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

On eligible builds `Review` opens the original web request. Keep wallet
connection, approval of each purchase and any hosted verification separate.
Link handles sign-in and consent. A confirmed connection completes setup
without approving a purchase or resuming the chat. For a purchase, show the
amount, currency, merchant and any test designation before opening Link.

For purchases with automatic continuation, the server queues the task
after confirmed approval. Refresh the same receipt on return and wallet
updates even when the action says `Completed`. Both
`Purchase approved · Payment unconfirmed` and
`Purchase submitted · Payment unconfirmed` leave settlement open. Show
success only when Link confirms it. A later failure, cancellation, expiry
or decline updates the result without a new purchase or continuation.

For iOS provider review show `Connect Link Wallet`, `Approve purchase` or
`Continue with Link` with `coins` and the provider hostname. Show provider,
status and explanation. Use `Connect Link Wallet`, `Approve on Link` or
`Continue on provider` in Safari. Reserve `Continue chat` for an explicit
continuation after authorization and `Done` for completion.

## Verification

- Compare an inline Cloud Browser request with grouped review. Open details,
  expand a list and dismiss without deciding. Reject a different source chat.
- Review a device batch after a duration change. Check a skipped device and
  distinguish the actual grants from a queued task.
- Compare connector sign-in, account authorization and a permission batch.
  Check the target, verification and expiry of an existing grant.
- Check single and grouped permissions with and without descriptions. Confirm
  the original scope stays visible and a queued follow-up preserves the decision.
- Save bank access on the web and return before and after `Continue`.
  Check that Play keeps the original links without financial controls.
- Compare a Gmail watch, one-run files and a draft. Cancel sign-in, reopen
  a completed request and check that no second input or send occurs.
- Compare an unconfirmed chat reset with failed-reply recovery. Check the
  provider result without redeeming another credit.
- Return to a Link purchase before and after settlement. Check focus and
  reachable actions in a short window with large text in both themes.

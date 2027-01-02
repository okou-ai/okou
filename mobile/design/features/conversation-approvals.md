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

1. **Mail or account authorization.** Use the
   [mail card](mail-review.md#conversation-card-and-link-routing) for a
   verified email draft or batch. To confirm a connector account and its
   scopes, use the dedicated
   [Connect entry](#connect-or-reconnect).
2. **Inline decision.** Show `Details` and `Allow` only when the request
   offers native approval, requires no further review and has no groups or
   unresolved error. `Allow` approves directly. `Details` opens the sheet.
   On Android keep these targets separate. Show them only if the title,
   scope, buttons and duration selector fit in full at the current width and
   text size. Otherwise keep the card height and open the full review in
   the sheet when tapped.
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
Changing the duration updates the label on each visible copy of the same
request in the chat without granting access. Only an explicit grant of remote
access, connector account access or connector permissions can trigger
[native verification](workspace.md#sensitive-actions) in this sheet.
Cancelling verification grants nothing. Recheck the displayed
request at submission. If the target, scope or available durations change,
show the revised request and require fresh confirmation.

On Android, disable decisions on every copy while preparing or sending a
decision. After a failed refresh, recheck the request on the next approval
tap before asking for verification. `Deny` skips both steps.

If the user cancels before sending, restore the controls and keep the
selected duration when it is still available. If verification fails, show
`Couldn’t verify your identity. Try again.` If verification succeeded or
was unnecessary and the decision never left the app, show `Couldn’t send
your decision. Try again.` Keep both decisions available when offered.
Preserve any earlier unconfirmed result. Reserve `Check status` for a
decision that may have been sent.

## Continuing the task

Only the server queues the next turn for a chat approval, always in the
original chat. “If requested” means the original request included a
follow-up. Never send a replacement message from the card.

| Request | Required result | Next turn |
| --- | --- | --- |
| [Cloud Browser](#cloud-browser-authorization) | Access approved | Automatic |
| [Remote access](#remote-device-access) | Approved, even if all devices were skipped | Automatic |
| [Tool form](#tool-forms) | Answer recorded, including a refusal | Automatic |
| [One-time Workspace operation](#one-time-workspace-operations) | Google confirms success | Automatic |
| [Gmail watch or one-run files](#gmail-requests) | Watch or requested files verified | Automatic |
| [Connector grants](#member-access-and-firewall-permissions) | Access approved | If requested |
| [Add or reconnect an account](#connect-or-reconnect) | Matching connection verified | If requested |
| [Channel setup](#connect-or-reconnect) | Channel connection verified for this member and workspace | If requested |
| [Single mail draft](mail-review.md#conversation-card-and-link-routing) | Send confirmed | If requested |
| [Drive batch](#drive-batch-uploads) | Every file uploaded successfully | If requested |
| [Link purchase](#link-wallet) | Purchase approved | If automatic continuation is enabled |
| [Bank access](#personal-banking-access) | Matching active grant | User selects `Continue` on the web |

Connector account confirmation, Link Wallet setup, mail batches and
[chat usage resets](#subscription-reset-in-chat) end without a new turn.
For inputs the app delivers, including browser input, Options and ordinary
questions, follow the [delivery and retry rules](conversation-cards.md#follow-ups).

## Decisions and receipts

When an approval can no longer be found, show a muted `Expired` with
`hourglass`. If access is denied, the target is unavailable for another
reason or the request belongs to a different action or chat, show
`Action unavailable` with `circle-alert`. Apply the same rule when opening,
refreshing, deciding or checking the request. Announce the status on the
disabled card. Neither state offers a retry or retains details from an
earlier review.

Show the same receipt on every copy of a request. Keep these facts distinct.

- **Decision.** Show the reviewed scope, decision time, duration and expiry
  where known. Pair the text with `circle-check` for approval or completion,
  `circle-x` for denial or cancellation and `hourglass` for expiry. Keep
  resolved and expired requests read-only. Check current access separately.
- **Queue.** Append `Task queued` to the card status only when the server
  confirms it, as in `Denied · Task queued`. Show it on its own row in the
  sheet. The task may still be waiting to run.
- **Outcome.** Use the actual grant, transfer or provider result. A request
  can stay pending after confirmation, and a payment can change after
  approval. [Check the original request](conversation-cards.md#loading-and-status)
  without repeating the decision or the operation.

## Cloud Browser authorization

Grant Cloud Browser access only for the verified chat. On iOS use
`Authorize` and then `Done` in the browser summary. Keep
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
- Devices can go offline during approval. Show the result for each device.
  Distinguish `Offline · skipped` from `Access granted`. If all were skipped,
  show `All devices offline · No access granted`. If individual results were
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
authorization.

To add or reconnect an account, `Review` opens the connector’s web sign-in.
Keep reconnection tied to the named account. A healthy default cannot
satisfy either request. If the target changes, require a new decision.
Returning from sign-in alone leaves the connection unconfirmed.

For channel setup, opening settings leaves the request pending. Wait for
confirmation of the channel connection even if setup finished in another tab.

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
existing permissions. Show retained grants and the expiry of new grants
when known.

For the iOS permission summary use `shield-check` and
`<connector> permissions` with `Allow <permission>` or `Deny <permission>`.
For batches show `Permissions requested` and `N services · M permissions`.
Distinguish `Checking permissions…`, `Saving permissions…`, `Continuing chat…`
and `Check permission status`. Reserve `Permissions allowed · Continue chat`
for a separate continuation offered by the feature. On confirmed delivery
show `Permissions allowed · Chat continued` and, in the sheet, `Permissions
allowed · Your chat has continued.` Keep `Permissions allowed · Chat not
continued` with any delivery error.

### Tool forms

Use `Review` to open the verified form on the web. Show the tool’s
question, source and choices. Supplying input grants no tool access.

For an Okou tool grant, identify the tool, connector, workspace scope and
duration. Hide private arguments and account identifiers. Only an explicit
grant can prompt identity verification. A service confirmation, such as a
[Google permission choice](#google-permission-choices), leaves Okou tool
permissions unchanged.

For ordinary questions use the
[chat controls](conversation-interactive-cards.md#chat-questions-and-form-controls).

## Personal banking access

On Android website APK and debug builds show `Review read-only bank access`
with the exact purpose. Apply [Google Play restrictions](#billing-and-link-wallet-handoffs)
on Play builds. `Review` opens the original banking page for account and
duration selection, identity verification, changes and revocation. Keep
credentials with the provider. Read-only access covers only the selected
healthy accounts and excludes automation runs.

Saving a grant leaves the chat waiting. At `Continue`, the server verifies
that the bank connection and grant are active. The same member must have
saved the grant in this workspace since the request, for the same purpose
and at least one account. On return show the recorded result and queue status.

**iOS** offers the card on App Store builds. In the dedicated banking review,
show `Purpose`, `Needs repair` with `Repair`, `Accounts` and `View on Web`.
Open Mastercard Data Connect in Safari. When access matches, make the list
read-only, hide the duration picker and offer destructive `Revoke` beside
`Continue`.

## Google approvals

### One-time Workspace operations

For a single operation such as restoring a file from Drive trash, review
the Google account, operation, targets and warnings on the web. `Allow`
authorizes that operation once. Explain that `Connect and allow` runs it
when sign-in succeeds with the matching account. Cancelling sign-in leaves
the request pending. `Deny` ends it. If the result is unclear, check Google
without repeating the operation, even when the card says `Approved`.

### Drive batch uploads

Use `Review` to check the Google account, destination folder and original
files on the web. Confirmation starts a background transfer. The request
can remain pending. Reopen the same review to see each file’s progress.
Keep successful uploads intact.

A Google prompt applies only to the file that paused. Retry a known failure
only when the review offers it and the user confirms. If an upload is
unconfirmed, stop and direct the user to `Check Drive`. Never upload that
file again from the request.

### Google permission choices

Review the account, operation, recipients and policy warnings on the web.
Keep the supplied choices and scope clear, including one-time or persistent
access. For Gmail distinguish individual messages from conversations,
reading drafts from sending and selected recipients from all recipients.
Preserve the subject, external sender warnings and any indication that a
list is incomplete.

For a decision while sending or discarding a reviewed draft, stay in
[Mail review](mail-review.md#google-approval).

## Gmail requests

A recurring watch and one-run file access require separate, enabled
requests in a writable chat. Verify the [original link](#review-from-a-chat-link).
Show the verified summary in chat. `Review` opens the web page for sign-in
and consent. If sign-in is cancelled or the account differs, leave the
request unconfirmed. Recheck when Gmail access changes.

### Gmail workflow triggers

Show the recurring rule, including the incoming mail conditions or applied
label and any required address. An unfiltered new-message rule matches
every incoming message. Select the mailbox on the web. Never substitute
the default for a requested address. On return show the verified workflow
and mailbox. Future matches start separate runs.

### One-run Gmail attachments

Show the verified sender and exact filenames in the sheet. Expanding the
group never fetches files. Consent covers only these files from the
indicated account, up to `25 MB` in total. The server verifies the account,
sender and files. Only the next run can use the private copies, for up to
24 hours.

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
already redeemed credit. Never spend another credit to check.
[Subscriptions and failed-reply recovery](models.md#usage-resets) have
their own confirmation and recovery steps.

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
Link handles sign-in and consent. Connecting a wallet authorizes no
purchases. Before opening Link for a purchase, show the amount, currency,
merchant and any test designation.

Refresh the same receipt on return and wallet updates even when the action
says `Completed`. Both `Purchase approved · Payment unconfirmed` and
`Purchase submitted · Payment unconfirmed` leave settlement open. Show
success only when Link confirms it. A later failure, cancellation, expiry
or decline updates the result without a new purchase or continuation.

For iOS provider review show `Connect Link Wallet`, `Approve purchase` or
`Continue with Link` with `coins` and the provider hostname. Show provider,
status and explanation. Use `Connect Link Wallet`, `Approve on Link` or
`Continue on provider` in Safari. Reserve `Continue chat` for an explicit
continuation after authorization and `Done` for completion.

## Verification

- On Android, cancel verification and check that both copies retain the
  selected duration. Compare a failed identity check with a connection
  failure before sending `Deny`. Neither should trigger a status check.
- Compare inline and grouped review. Dismiss without deciding and reject a
  different source chat. On expiry or lost access, check that the sheet
  closes and each copy announces the correct status. A refused tool request
  can show both `Denied` and `Task queued`.
- Review a device batch after a duration change. Compare the selected
  duration and receipt across copies. Check a skipped device and
  distinguish the actual grants from a queued task.
- Compare connector sign-in and account confirmation. Check single and
  grouped permissions with and without descriptions. Verify the target,
  scope, identity check and expiry of retained grants.
- Reopen a Drive batch after one upload succeeds and the next is unconfirmed.
  Keep the first result and show `Check Drive` on the web. Verify neither
  file uploads again and no task is queued.
- Save bank access on the web and return before and after `Continue`.
  Check that Play keeps the original links without financial controls.
- Compare a Gmail watch, one-run files and a draft. Cancel sign-in, reopen
  a completed request and check that no second input or send occurs.
- Compare an unconfirmed chat reset with failed-reply recovery. Check the
  provider result without redeeming another credit.
- Return to a Link purchase before and after settlement. Check focus and
  reachable actions in a short window with large text in both themes.

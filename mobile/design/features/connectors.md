# Connectors

This chapter covers service discovery, connected accounts, authorization and
permissions. [Custom connectors](custom-connectors.md) owns user-defined
services, their configuration and sharing.

## Catalog

Use [catalog cards](../shared/components.md#catalog-cards),
[directory actions](../shared/components.md#tool-directories-and-actions) and
[catalog refresh](../shared/state-and-feedback.md#catalog-memory-cache). Show
short category names in filters and full names on detail. Use a readable
capitalized title for an unknown category. Exclude integration-managed
connectors such as Feishu from search, directory and detail.

Show the service description, custom protocol and target, or account status.
For connected services use words without a dot. Use the shared attention label
when accounts need repair. Keep mark space on error, using `plug` for a missing
built-in logo. Invert only designated marks in dark mode. Reflect changes from
chat and mail review on the open service and in the directory.

### Workspace search

In Android [Workspace search](workspace-search.md), match name, slug, custom
target or saved account identifiers. Use the shared
[section headings](../shared/components.md#list-rows-and-segmented-lists) and
`+ New` header action. Disable creation while unavailable or already creating.

Saved built-in accounts can appear as soon as the service catalog supplies
their display names and icons. Keep the service slug out of the title. Wait
for the account overview before placing a custom service in an unconnected
group or concluding that the workspace has no connected accounts. If the
overview fails, keep available service details accessible with a chevron.
Show the add indicator only for a confirmed empty account list. If access to
the overview or a built-in account list is denied, hide the affected accounts
in search, the catalog and the open service. Keep them hidden until access is
confirmed again, even across app restarts. When a service request starts
after the overview request and confirms its accounts, keep them visible
even if the older overview fails after the user returns to the list or
switches services. On reentry, keep the preview read-only until the
service confirms access again. Once access returns, opening `Permissions`
keeps the accounts the service just confirmed and shows current grants.

On Android, the directory, search and open service share the same account
list. Keep accounts newest first as the directory and service details load,
even when an older account is the default. When the directory confirms a
service has no accounts, show `Connect` in its usual place. Keep it disabled
until the service confirms the list.
When an account is renamed elsewhere, show its new name and stop
matching the old name in search. Keep any draft in the open name editor.
A name change alone leaves the account's confirmed actions available. When
accounts are added or removed, update both panes together, close editors for
removed accounts and wait for the service to confirm the new list before
enabling account changes.

Combine scope with `Any category` and sorted built-in categories in the
[secondary filter](../shared/components.md#search-bars-and-filters). Selecting
`Custom` clears category. Choosing a category there returns to `All`.

- **All** shows `Connected` first, including expired, incomplete and
  permission-update accounts. Follow with unconnected `Custom` entries, then
  curated `Recommended` built-ins available to the workspace. Sort the first
  two groups by name and show each service once.
- During search or category filtering show connected matches above other
  results. Label the second group `Discover` only when both appear.
- **Connected only** requires a workspace account. Category filters narrow
  results to built-ins. For `No accounts connected yet` offer
  `Discover connectors` to reset to `All`.
- **Custom** uses the
  [custom catalog](custom-connectors.md#catalog-and-detail-presentation).

### Settings and composer

In iOS [Settings](settings.md#settings-layout), pin `Connected` / `Discover`
above the built-in catalog. Offer `Find connectors` and pull to refresh. Group
saved services into `Needs attention` with `Reconnect required` and `Connected`
with account count. Use `No connectors yet` or `No connectors found` on empty
search. Discover has `All` and sorted categories, `Connected` on linked cards
and `Refresh` on failure.

Open the composer `Connectors` sheet from `+`. Mark an uncertain change with
`Confirm settings` and `circle-alert`. List connected built-in and custom
services under `Services`. Show search above 20 services or while active.
`Add connectors` opens Discover. A service opens chat account choices with
`Permissions` (`sliders-horizontal`) and `Manage accounts` (`users`) where
available.

Below Services, `Cloud Browser` (`globe`) shows `Available in this workspace`
or `Unavailable in this workspace` for new and existing chats. Approve
[browser requests](conversation-approvals.md#cloud-browser-authorization)
in the conversation.

## Service detail and accounts

Center the detail logo, Title 3 name, muted description and compact
actions in the hero card. Use `20` padding, `12` between groups, `4` below the
name and `8` before actions. Use the
[directory tile](../shared/components.md#tool-directories-and-actions) with a
`36` mark, `FieldFill` on Android or `state-hover` with a hairline on iOS.
Allow description selection on iOS. See
[custom marks and subtitles](custom-connectors.md#catalog-and-detail-presentation).

Offer primary `Connect` (`plug`) for the first account, then secondary
`Add account` (`plus`). Offer secondary `Permissions` (`shield-check`) for
built-ins with [firewall permissions](#firewall-permissions). Use equal-width
actions `8` apart on Android, stacking above `1.3×` text. Keep actions stable
while loading.

Below accounts show `Facts` with `Status` (`Connected` / `Not connected`),
`Category` and `Sign in with`. iOS adds a green check for connected services
and lists labels and descriptions under `Connection methods` when multiple are
available.

### Account management

- **Android** shows `Accounts` while loading, on failure or with saved
  accounts. Group rows with name, identifier, status and chevron. Mark
  `Reconnect required`, `Permission update required`, `Setup incomplete` and
  `Setup unavailable` for attention. Open an
  [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  with any urgent `Update permissions` or `Reconnect` above policy. Offer
  proactive reconnect when supported, rename and destructive disconnect.
- **iOS** shows a compact `Manage accounts` row with count and a separate
  reconnect warning when needed. Repair one account directly or open management
  for several. Offer `Load more` for later pages and `Find accounts` above
  six accounts. Give each account a grouped section, repair action, inline
  policy and `ellipsis` menu for reconnect, rename and disconnect.
- For `Rename` on Android, trim surrounding whitespace as on the web. Enable
  `Save` only for 1–255 Unicode code points that differ from the trimmed
  saved label. The iOS `Rename account` alert accepts up to 255 trimmed
  characters. A blank override restores the original account label as an
  explicit exception to
  [required names](../shared/components.md#menus-panels-and-confirmation-dialogs).

### Disconnect

Confirm the account and explain the effect on chats and automations. Keep
Cancel available. Removing the last account leaves service detail open.

On Android show `Checking account usage…` when opening or rechecking after
changes or foreground return. Enable `Disconnect account` only for confirmed
usage. Show the number of chats that explicitly selected
this account when positive. On failure keep
`Couldn’t check where this account is used.` or the network error in the
dialog. If chat selections changed, check again before allowing a manual retry.
The iOS `Disconnect account?` sheet shows `<N> chats use this account.`
including zero.

### Access policy row

Policy applies to this member across workspace chats. Offer `Allow for 1 hour`,
`Allow for 24 hours`, `Allow for 7 days`, `Allow always` and `Deny`. Expiry
leaves the policy editable without reconnecting.

- **Android** opens a `244`-wide anchored menu from `Access policy`. Check
  permanent choices only. Show the permanent choice, `Access expired` or
  localized remaining time rounded up to the minute. Reflect selection
  immediately and keep other actions available. Follow
  [write recovery](../shared/state-and-feedback.md#write-results-and-reconciliation)
  with `Couldn’t save the access policy change.` or
  `Couldn’t confirm the access policy change.` in the panel or detail.
- **iOS** uses an inline `Allow` / `Deny` menu with `<1h`, `Nh`, `Nd`, `Always`
  or `Expired`. Explain `Applies across your chats.` in chat and account
  management. Wait for confirmation before another change.

## Firewall permissions

`Permissions` controls a built-in service’s operations across chats and
accounts. Group in catalog order with `Other` last and omit empty groups.
Search locally by name and description. Stage individual or batch changes and
`Reset` in one draft. Allow or deny individual operations. Restore defaults,
including ask, through Reset. Keep `Cancel` and `Apply` in the
[action bar](../shared/components.md#tool-directories-and-actions).

### Android permissions

Allow a read-only preview before connection with
`Connect an account to edit these permissions.` Any saved account enables
editing, even if denied or needing repair. Keep `Search permissions` visible
and disabled
through initial loading or failure.

- Use [segmented groups](../shared/components.md#list-rows-and-segmented-lists)
  with policy summary and overflow actions. Expand a sole category. Use
  `All permissions` for multiple uncategorized operations. Order by base name
  then suffix with read first. Combine equivalent permissions. Keep
  `Other endpoints` separate from named batch actions. Search shows flat
  results with `Clear search`.
- Offer the [account durations](#access-policy-row) per permission. Show
  remaining time or the read-only `Ask every time` default. Apply edits without
  changing untouched expirations. Reset clears all overrides before subsequent
  edits.
- Enable `Apply` for a difference or explicit retry after an uncertain save.
  Keep `Saving…` in place, block exit during save and retain edits with inline
  failure feedback. In short windows (below `480` or `240` usable height)
  scroll actions with the list. Refresh permissions and approval cards while
  preserving edits. Confirm discard on dirty Back.

### iOS permissions

Show only after connection. Push a grouped page with `Find permissions` and
`<connector> · All chats and accounts`. Confirm `Reset permissions?` with
`Apply to save.` Choose `Allow for` (1 hour, 24 hours, 7 days or Always) for
staged allows.

Offer `Set all permissions` or `Set category` with `Allow all` and `Deny all`.
Category rows show `Allow`, `Deny`, `Ask` or `Mixed`. Open individual choices
with `Apply on the Permissions page to save.` Place unrecognized operations
under `Unknown operations`. Cancel or Back from Permissions discards unapplied edits.

## Authorization

Name the service and the selected account. Use `Connect` for the first account,
`Add account` for another, and `Reconnect` for a repair. Keep the saved method
and default account unchanged during repair. Show the added and removed scopes
for a permission update before opening the provider. Keep account access and
operation approvals separate. Repairing an account never grants access to it.

When the account and method are known, start authorization on that tap. Pause
for a required notice, a method choice, or input. Keep confirmed data
visible until the chosen account connects. Show failures inline in error red
and leave cancellation quiet. Clear temporary credentials on completion, exit,
expiry or workspace change.

- **Provider consent** uses native Google authorization where available on
  Android and supported installed apps (Strava, plus TikTok and Dropbox on
  iOS). If unavailable or unable to launch, open
  [browser consent](../shared/layout-and-navigation.md#external-links).
  Returning alone never confirms a connection.
- **Device code** shows a selectable monospace code. Use `Continue to provider`
  on Android or `Open authorization page` on iOS. Offer a fresh start on expiry.
- **Returned code** uses a protected field for up to 4,096 trimmed characters.
  Android changes `Confirm code` to `Checking…`. The iOS `Authorization code`
  field pairs with `Submit code` and `Submitting code…`.
- **Manual setup** uses labeled fields, masked secrets and option pickers. Show
  required or optional hints and examples. Enable submission once required
  values are present. For a service without sign-in or fields, connect on the first tap.
- **Android** uses one panel. Keep fields visible above actions and preserve
  edits when expanding numbered `Setup instructions`. Reset expansion when
  switching methods. Show guidance directly without manual fields. Preserve
  emphasis and open only absolute HTTP(S) links without credentials. For custom
  reconnect show `Configured` where applicable. The collapsible Basic helper
  rejects `:` in usernames and clears drafts on direct secret edit or exit.
- **iOS** opens simple browser consent directly in the default browser without
  requiring Okou sign-in there. For choices, inputs, notices or native app
  support, present `Connect service` or `Account` for member approval, with
  method and start options and inline guidance.

### Post-connect account naming

After `Connect` or `Add account` from Android service detail, offer an unnamed
new account a [same-level step](../shared/motion.md#adaptive-panel-transitions)
in the open panel. Skip repairs, conversation cards, mail recovery and already
named accounts.

Show `Name your <connector> account`, the identifier if known and
`Optional. You can rename it anytime.` Focus the field. Match trimmed input to
wrapping `Primary`, `Secondary`, `Personal`, `Work`, `Customer` and `Company`
presets. Tapping the selected preset clears the field. Manual rename omits
presets.

`Skip`, Back and outside dismissal leave the name unchanged. Enable `Save` and
keyboard Done for a changed name under the same [Android rename rules](#account-management).
Leave blank input free of errors. Show
`The account name exceeds the character limit of 255.` for overflow. Keep the
keyboard open and lock dismissal while `Saving…`. Follow
[shared editing](../shared/state-and-feedback.md#editing-and-saving) with
`Couldn’t save. Your changes are kept.` Close on access loss, deletion or a
confirmed name arriving before local edits.

## Verification

- Check grouping, filters, search, empty states and card versus add actions
  as service details and accounts become available.
- Check account repair, rename, usage confirmation and removal of the last
  account.
- Confirm policy scope, expiry, known failures and uncertain changes.
- Check read-only permissions, batch scope, Reset, Apply and discard.
- Check provider cancellation, unavailable app, invalid code, expiry and
  permission repair.
- Check optional naming, keyboard focus, wrapping and feedback in narrow and
  wide layouts.

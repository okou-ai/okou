# Connectors

## Catalog

Show built-in connectors available in the active workspace. A catalog
row represents a service, with accounts managed inside service detail.
Use phone list-to-detail navigation and two-pane browsing on wide
windows. Returning to the directory preserves its query, scope, category,
and scroll position. Restore keyboard focus to the originating row when available.
Use the [shared tool directory](../shared/components.md#tool-directory-and-actions)
and [catalog cache](../shared/state-and-feedback.md#catalog-memory-cache).

Place the full-width search field first, within the shared 730dp directory
width cap. Below it, use the shared `FilterChip` strip with `Discover` and
`Connected` in that order. Put the category filter at the trailing edge of the
strip, with an 8dp gap and a 12dp end inset so its 40dp state circle aligns
with the search field's 16dp end inset. Use a Material 3 `IconButton` with a
24dp icon in a 48 × 48dp target, `SecondaryContainer` / `OnSecondaryContainer`
when a category is active, and the shared anchored menu. Keep query and service
category when switching scope. At large text sizes, scroll the scope options
independently of the category button. A directional key toward the other scope
selects and reveals it. From `Connected`, moving toward the trailing edge
focuses the category button and keeps the current scope.

- Discover starts with Web's cross-category curated `Recommended` order,
  filtering to workspace-available services. Use the 13/20sp supporting
  group header aligned with row content. A query searches available
  built-in services. A selected category limits its scope.
  `Any category` clears category. Clearing the query restores its category
  list or Recommended when unrestricted.
- Connected lists services with workspace accounts and also searches
  account names or identifiers. Include expired and permission-update
  accounts. Confirm an empty account result before showing
  `No accounts connected yet` and `Discover connectors`. An empty filtered result can clear its
  query or category. Allow search and category browsing even with
  an empty curated list.

## Service detail and accounts

Show purpose, linked accounts and permissions the service can request.
Actual permissions are authorized in the service flow. Use
`Connect account` for the first account and `Add account` for additional accounts,
with the shared tool button variants. Keep service and account display
stable until a confirmed result, then update its original row.

| Region                 | Specification                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| ---------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Service mark and title | Catalog uses a 40 × 40dp 12dp-rounded theme surface-variant backing, a 20dp brand mark and 12dp to label. Detail uses 48 × 48dp, 12dp corners, 24dp mark and 12dp to title. Chat account group uses 20dp mark with 8dp gap.                                                                                                                                                                                                                          |
| Brand state            | Reuse the same centered, aspect-fit service art across surfaces. Apply the supplied scale and clip to its frame. Only assets designated for inversion invert in dark. Keep colored brands in their original color. Reserve the leading space before or on error. First successful load fades in 150ms decelerating. Reuse cached art or update theme immediately. Reduced motion presents directly. The icon is decorative when the name is present. |
| Detail groups          | Use shared 24/32sp title and 16/24sp description. Separate accounts and permissions with 1dp theme border and 16dp group top and inner spacing. Primary account action is 8dp below the last row.                                                                                                                                                                                                                                                    |
| Account row            | 16/24sp name, 13/20sp identifier and status, 4dp between lines and a shared trailing chevron. Grow with type. Use `Error` with text for required reauthorization or permission update, supporting color for other states.                                                                                                                                                                                                                            |

An available account panel contains its identifier and a Material 3
`Switch` for Default Enabled. Hold the last confirmed value on the
switch and row until confirmation, then update both. This affects chats
that adopt workspace defaults. Explicit per-chat choice wins. Use the
shared editor for account rename. Trim ends and require a nonblank
name of at most 255 characters. Cancelling rename, authorization, or
disconnect restores the account panel and source focus.

`Reauthorization required` and `Permission update required` expose their matching repair.
Successful repair updates that account. Cancel or failure preserves
previous state. Keep other accounts available. For disconnect, use
the shared confirmation with the selected account and impact on chat
and automation. Confirmation removes the account and returns to service
detail. Removing the last account removes the service from Connected
while leaving that detail open. Unknown result uses failure handling
and normal synchronization. Returning to a chat or automation restores
its origin. Report operation failures there or refresh failures using
the shared read feedback.

## Authorization

Connect, Add, Reauthorize, and Update permissions open one adaptive
panel headed by action and service, including the account name when
known. One method opens directly. Multiple methods use whole-row
Material 3 `RadioButton` choices, at least 48dp high. Repair uses
the account's original method. Use shared fields, headings and buttons.
Account and operation copy is 14/20sp with 16dp side insets. Use an
8dp gap between bottom secondary and primary actions and allow wrap.
Keep the bottom actions separate from scrolling content.

| Method                | Interaction                                                                                                                                                                                                                                 |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Browser authorization | Hand off to the system browser for actual permission confirmation. On return verify the original attempt and its confirmed account. While incomplete, offer its existing visit and verification actions.                                    |
| Device code           | Provide selectable 22/28sp monospace code 8dp from instructions and `Continue to provider`. Use provider expiry. Track one original request and wait status. On expiry or rejection explain locally and allow a new user-initiated attempt. |
| Returned code         | Use the secured outlined field, trimmed code of at most 4,096 characters, and one reserved `supportingText` line for validation and verification outcome. Show `Checking…` in the action. Clear temporary values on exit.                   |
| Manual setup          | Use only required provider fields, protected text for secrets, and the shared radio row for account type or configuration choice. Enable submit when required data are ready.                                                               |
| No sign-in            | Confirm and check the connection in the same panel.                                                                                                                                                                                         |

On verification retain inputs, previous account and configuration,
step and action slots. Guard duplicate submission. Confirm and update
only an account tied to that authorization result. Explain local failure
using `Error` in the original field or operation status area. Clear
temporary credential input after completion, cancellation, or leaving.
Use the system browser for provider web URLs.

## Connectors in chat

From the composer use two levels in the same adaptive panel, in new
chat, Project chat draft or an existing chat. Phone uses the bottom
sheet or compact full-screen panel, wide uses the centered panel with
the conversation visible behind. Keep heading and Back fixed,
scroll body independently, and transition only the affected content.

1. **Overview.** Share the Connected service row, two-line skeleton,
   empty format, leading mark, typography, and trailing chevron.
   Supporting line includes account count, even if one, and known
   status when available. Rows needing permission repair remain
   openable. Empty shows `No accounts connected yet`. `Manage connectors` opens the
   catalog and Back restores overview. Reopen from composer to
   refresh once, showing a same-chat or draft cache when still
   valid. Back from level two uses the current overview.
2. **One service.** Use service title. Minimum row height 72dp,
   12dp side and 8dp vertical padding, `bodyLarge` name,
   `bodyMedium` supporting identity, policy, and time. Allow wrapping.
   Use a standard Material 3 `Checkbox` for access, a default
   `TextButton` for account repair and the shared outlined selector
   for member policy. Use 48 × 48dp minimum targets. Return to the
   same service row and its scroll. Completing or cancelling repair
   restores this service and account.

Use workspace default account settings initially. Keep explicit new
chat choices with its draft. Existing chats project changes and
hold Send while account access is pending. Confirmed execution uses
current authorization and saved selection. Failure restores the
confirmed choice and explains it. Expose Restore All Connector
Defaults when an explicit chat choice exists.

Member-level access uses a member policy in place of chat checkboxes.
Options are disallow, always, one hour, 24 hours, and seven days.
The policy applies to that member across this workspace's chats and
drafts. Show effective value and real time remaining, with `Expired`
on expiry. Keep the previous effective policy while submitting.
On confirmation update the shared policy for that account.

Cache overview and service accounts by current chat or draft and
policy by member, workspace and connector account. Each lasts ten
minutes from its own successful read. Second level reuses valid data
and reads only missing or expired portions. Read policy only when
member access is enabled. Changing one policy leaves other
expiration times intact. Coalesce concurrent opens. Exit chat or
draft ends its overview and account detail scopes, while the member
policy cache follows its workspace scope.

Use normal read feedback with no usable data. Terminal refresh with
overview keeps the list and shows one panel Snackbar. Unavailable
policy state keeps readable accounts and the authorization entry
and explains the failure in the affected section. Refresh scopes
affected by connection, disconnection, permission or scope change.
Return through overview, Chat Options, and input, restoring draft,
caret and keyboard.

## Acceptance scenarios

- Verify Recommended, keyword and category, Connected with an expired
  account, and clear on both widths and both themes. Load or fail the
  leading brand art and check stable title and row geometry.
- At 320dp and 200% font scale, use the direction keys to move from Discover
  to Connected, to the category button and back. Each focused scope label
  stays fully visible. Moving between Connected and the category button
  preserves the selected scope.
- Connect with browser, device code, and protected code input.
  Verify current attempt receipt, expiry and cancellation. Reauthorize,
  change defaults, rename and disconnect, including an unknown result
  and removing the final account.
- Open the chat picker cold and from cache, then a service with
  wanted or missing policy. Verify independent expiry, scoped default
  versus explicit choice, disabled Send during pending writes and
  selection rollback. Verify refresh failure with an existing list
  and position and focus across Back.

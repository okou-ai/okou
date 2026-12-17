# Connectors

## Catalog

Host the connector catalog inside the `Connectors` category of the unified
[workspace search](inbox.md#workspace-search) omnibox hub. Show built-in
connectors available in the active workspace. A catalog row represents a
service, with accounts managed inside service detail. Use phone list-to-detail
navigation and two-pane browsing alongside the omnibox hub on wide windows.
Returning to the hub preserves its query, scope, category, and scroll position.
Restore keyboard focus to the originating row when available. Use the
[shared tool directory](../shared/components.md#tool-directory-and-actions)
and [catalog cache](../shared/state-and-feedback.md#catalog-memory-cache).
An open directory refreshes once when the app returns to the foreground.
Account changes confirmed in a conversation or mail review invalidate the
directory and chat picker, including when the authorization panel has closed.

Use the shared workspace search field for service and account search, and host
both scope (`All` / `Connected only`) and service category (`Any category` +
sorted categories, separated by a divider) inside the trailing `filter_list`
`WorkspaceMenu` on the category strip. Place the filter `IconButton` (24dp icon
in a 48 × 48dp target, 12dp end inset with an 8dp gap from the scrolling chip
strip so its 40dp state circle aligns with the 16dp outer edge) using
`SecondaryContainer` / `OnSecondaryContainer` whenever `Connected only` or a
specific category is active. Keep query and category when switching scope, and
keep query and scope when switching category. Catalog rows and loading
skeletons use 16dp-inset segmented
[list rows](../shared/components.md#list-rows) aligned with the search pill
edges (8dp top spacing when unheaded); rows inside
[connectors in chat](#connectors-in-chat) remain flat transparent `ListItem`
rows on the sheet surface.

- In the default `All` scope with no query and `Any category`, show
  `Connected` services first (sorted by name, including expired and
  permission-update accounts), followed by Web's cross-category curated
  `Recommended` group filtered to workspace-available services and
  deduplicated against slugs already listed under `Connected`. Use the shared
  `titleSmall` (14/20sp, weight 500) supporting group header aligned at 16dp
  with 8dp top padding on the first heading, 12dp top padding on subsequent
  headings, and 8dp bottom padding above each segmented group.
- When searching by keyword or filtering by category in `All` scope, show
  matching `Connected` services (matching service name, slug, or saved account
  names, emails, usernames, or external IDs, including when an account has more
  than one identifier) above deduplicated discovery matches (`Discover` heading
  when both sections are present; unheaded when only discovery matches exist).
  `Any category` clears category; clearing the query restores the active
  category list or `Connected` + `Recommended` when unrestricted.
- In `Connected only` scope, list only services with workspace accounts,
  matching service metadata, category membership, and saved account names or
  identifiers. Confirm an empty account result before showing
  `No accounts connected yet` and `Discover connectors` (which returns scope to
  `All`). An empty filtered result can clear its query or category. Allow
  search and category browsing even with an empty curated list.

## Service detail and accounts

Show purpose and linked accounts. For services with firewall rules, show the
`Permissions` navigation row below the accounts. It opens the
[firewall permissions page](#firewall-permissions). Use
`Connect account` for the first account and `Add account` for additional accounts,
with the shared tool button variants. Keep service and account display
stable until a confirmed result, then update its original row.

A direct connector detail opened from chat or a workflow uses full-window
[horizontal slide-over page motion](../shared/components.md#motion). Back returns
to the originating chat or workflow control.

| Region                 | Specification                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| ---------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Service mark and title | Catalog uses a 40 × 40dp 12dp-rounded theme surface-variant backing, a 20dp brand mark and 12dp to label. Detail uses 48 × 48dp, 12dp corners, 24dp mark and 12dp to title. Chat account group uses 20dp mark with 8dp gap.                                                                                                                                                                                                                          |
| Brand state            | Reuse the same centered, aspect-fit service art across surfaces. Apply the supplied scale and clip to its frame. Only assets designated for inversion invert in dark. Keep colored brands in their original color. Reserve the leading space before or on error. First successful load fades in 150ms decelerating. Reuse cached art or update theme immediately. Reduced motion presents directly. The icon is decorative when the name is present. |
| Detail groups          | Use shared 24/32sp title and 16/24sp description. Separate accounts and permissions with 1dp theme border and 16dp group top and inner spacing. Primary account action is 8dp below the last row.                                                                                                                                                                                                                                                    |
| Account row            | `bodyLarge` (16/24sp) name, `bodyMedium` (14/20sp) identifier and status, 4dp between lines and a default 24dp trailing chevron. Grow with type. Use `Error` with text for required reauthorization or permission update, supporting color for other states.                                                                                                                                                                                         |

The account panel shows the account's distinct identifier and connection
status below its title. Show the same member policy as the
[chat picker](#connectors-in-chat) in an `Access policy` list item. Align
the scope copy, status and action labels with the row content. Separate
the policy from Rename and Disconnect with a theme divider. Put any
required connection repair next to the connection status, above the
policy. Selecting a policy displays the chosen value
immediately across both service detail and the chat picker, projecting
remaining duration from the current time for timed grants until server
confirmation supplies the authoritative expiration. Save silently in the
background without inline saving text, layout shifts, or locking Rename,
Disconnect, Back, or panel dismissal. Consecutive selections for the same
account coalesce and save in order, settling only the submitted write
while preserving newer choices. Safe recoverable failures follow
[bounded automatic retries](../shared/state-and-feedback.md#automatic-retries).
After rejection or retry exhaustion, drop only the submitted change.
If the outcome is unknown, invalidate the affected account's policy in both
the directory and chat options. Refresh the open account view through its
usual read or reload on reentry. Preserve newer choices. Show one
`Couldn’t confirm the access policy change.`
[Snackbar](../shared/state-and-feedback.md#snackbar-and-undo) in the open
account panel, or in service detail if the panel has closed. Use the
shared editor for account
rename. Trim ends and require a nonblank name of at most 255 characters.
Cancelling rename, authorization, or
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

## Firewall permissions

Use a child page with the small `Permissions` app bar, a 720dp content limit
and the standard 250ms horizontal slide-over page transition. Push in the detail
pane on wide directory layouts. An entry from Chat Options opens full-window.
For clean and read-only permissions, use [predictive Back](../shared/layout-and-navigation.md#back-and-restoration).
From the directory, preview the service detail in its pane and restore its
scroll position and Permissions row focus on commit. From a direct Chat
Options entry, return to the opening row in Chat Options. A pending edit
requires discard confirmation on release, and saving keeps the page open.

Firewall rules apply to the member's chats and saved accounts for this service
throughout the current workspace. Any saved account enables editing, including
accounts that need repair or have a denied account access policy. With no
saved account, show the catalog and its defaults with a short explanation
that connecting an account enables editing. Read only the catalog in this mode.

- Use the shared workspace search field. Filter permission names and
  descriptions on committed text, and show flat results while searching.
  Use the shared empty state and `Clear search` when there are no matches.
- Use a lazy list and the shared segmented list geometry. Put categories in
  catalog display order, omit empty groups and add a trailing `Other` group
  for unmapped items. Order names by base name followed by their suffix,
  with `read` first. Expand a sole category by default and collapse multiple
  categories. Leave 12dp before each subsequent category heading. Show the
  effective group policy and a separate 48dp batch menu beside its expand
  control, using the shared [More symbol](../shared/components.md#icons)
  (`more_horiz`). For an uncategorized catalog, offer `All permissions`
  above the list when there is more than one rule to edit.
- Use one permission per name across HTTP and MCP. A single edit applies
  to all matching routes. Show approved tools in the member’s list. Reset
  removes every custom grant for this connector, including hidden search
  results and permissions from all servers. Refresh the list after reset
  or when new names appear.
- When the catalog supports unknown endpoints, show `Other endpoints` in
  its own section, including when it matches a search. Keep this rule
  outside named-permission batch actions. It has the same policy choices
  as a named rule.
- Use the [access policy menu](#access-policy-row) and its five choices for
  each editable rule. Display `Ask each time` when this is the effective
  catalog default. Show localized time remaining for active grants and
  fall back to the applicable catalog default when they expire. Wrap names
  and descriptions, including long unbroken names. Read-only rows show the
  effective label without a menu or expand icon.

Stage individual and batch changes in one local draft. Place
`Reset to defaults` in the permissions page's top app bar overflow
(`more_horiz`). It stages a reset in the same draft. Show the defaults
immediately and allow additional edits before applying. The bottom
`Cancel` and `Apply` actions use shared form geometry with a 1dp
`OutlineVariant` divider. Keep them pinned when there is room and scroll
them with the content in short windows (under 480dp) or when the list and
actions have less than 240dp of height below search. Back and Cancel confirm
discard when the pending action would change persisted rules.

Show wrapping save-error text 8dp above the actions. Use the shared
[size transition](../shared/components.md#motion) for changes in status
height and update immediately at zero animation scale. Keep pinned controls
anchored at the bottom during the transition. Show refresh failures as a
[Snackbar overlay](../shared/state-and-feedback.md#snackbar-and-undo) 8dp above the list
viewport bottom, including when the actions scroll with the content.

Enable Apply for a difference against confirmed grants. If a save is
unconfirmed, keep explicit edits and resets actionable even when they match
the old grants. Recheck for differences on the next confirmed read or save.
Save once, locking editing and page exit during the request. Use
`Saving…` in the Apply slot. A normal save patches changed rules only and
leaves the expiry of untouched grants intact. Selecting permanent allow
clears a timed grant's expiry. A staged reset replaces grants with the final
non-default rules and timed overrides. A reset alone clears explicit grants,
including grants that matched the defaults. Keep reset available if the
last saved grant expires while the editor is open.

Reuse confirmed catalog and grant reads within the workspace's ten-minute
memory cache. Connector permission changes refresh visible approval cards
and invalidate both cached grants and the member’s permission list. In an
open editor, refresh both in place. If another device resets permissions,
remove the deleted tools from the list and draft. Keep edits to the
remaining rules and recalculate Apply against the new baseline. On a
recoverable save failure, keep the draft and show form feedback. If the
result is unknown, mark grants stale for the next normal read and describe
the retained rules as edits. Refresh the catalog after a stale rule is
rejected. If access is lost, retire the grant data and edits. Show catalog
defaults when the catalog remains available.

## Authorization

Connect, Add, Reauthorize, and Update permissions open one adaptive
panel headed by action and service, including the account name when
known. One method opens directly. Multiple methods use whole-row
Material 3 `RadioButton` choices, at least 56dp high. Repair uses
the account's original method. Use shared fields, headings and buttons.
Account and operation copy is 14/20sp with 16dp side insets. Use an
8dp gap between bottom secondary and primary actions and allow wrap.
Keep the bottom actions separate from scrolling content.

| Method                | Interaction                                                                                                                                                                                                                                 |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Browser authorization | Open provider consent in a Custom Tab. On return verify the original attempt and its confirmed account. While incomplete, offer its existing visit and verification actions.                                                                |
| Device code           | Provide selectable 22/28sp monospace code 8dp from instructions and `Continue to provider`. Use provider expiry. Track one original request and wait status. On expiry or rejection explain locally and allow a new user-initiated attempt. |
| Returned code         | Use the secured outlined field, trimmed code of at most 4,096 characters, and one reserved `supportingText` line for validation and verification outcome. Show `Checking…` in the action. Clear temporary values on exit.                   |
| Manual setup          | Use only required provider fields, protected text for secrets, and the shared radio row for account type or configuration choice. Enable submit when required data are ready.                                                               |
| No sign-in            | Confirm and check the connection in the same panel.                                                                                                                                                                                         |

On verification retain inputs, previous account and configuration,
step and action slots. Guard duplicate submission. Confirm and update
only an account tied to that authorization result. Explain local failure
using `Error` in the original field or operation status area. Clear
temporary credential input after completion, cancellation, or leaving.
If another operation loses access to the service's accounts or policies,
or saves or loses the response to a policy change while verification is
reading the accounts, recheck them against the original receipt. An
account-list denial clears that service's rows from both the directory and
the chat picker.
Provider URLs, including device-code and returned-code flows, follow the
[external link rule](../shared/layout-and-navigation.md#external-links).
Show a launch failure in the panel's operation status area or the code
field's supporting text for returned-code authorization.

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
   openable. Empty shows `No accounts connected yet`. `Manage connectors` opens
   the omnibox hub directly on `Connectors` with input unfocused and the IME
   hidden, and Back restores the overview. Account-specific links open service
   detail directly and Back restores that service view. Back from a service
   returns to the overview at its previous scroll position.
2. **One service.** Use the service title. The body uses transparent Material 3
   [list items](../shared/components.md#list-rows) with the account name as
   the headline. Put a distinct identifier and the effective policy in the
   supporting slot. Align scope and feedback copy with the row content.
   Let names, identifiers and policy text wrap. An account needing repair
   has explanatory supporting text and a navigation chevron. That whole
   row opens the matching account panel. Completing or cancelling repair
   restores the service and account. Show a `Permissions` row below saved
   accounts for services with firewall rules. Returning from the full-window
   permissions page restores this service view and focuses that row.

On phones, the contextual directory pushes from the conversation or new-chat
draft and pops back with the 250ms
[horizontal slide-over page transition](../shared/components.md#motion). Opening a
connector detail pushes one level deeper. [Predictive Back](../shared/layout-and-navigation.md#primary-page-transitions)
from the directory reveals the originating draft or conversation live with
input and accessibility disabled until Back completes. Cancelling keeps the
query, filters and list position.
Completing returns to the same conversation or draft and restores the
Connectors overview in Chat Options. Wide windows keep the two-pane layout.

### Access policy row

Use the same Material 3 list geometry in the chat picker and the account panel.
The whole row opens the existing [anchored menu](../shared/components.md#menus-panels-and-confirmation-dialogs)
and has a 24dp trailing `expand_more`. Use the native touch and focus treatment
and return focus to the originating row on selection or dismissal. In the
account panel the account identity is already above the row. Name the control
`Access policy` there. Reserve the supporting policy line while the chat
picker reads a policy. If the policy cannot be read, retain the account's
identity and use the existing read feedback.

Show workspace scope above the rows. Present the effective policy and time
remaining in the supporting slot. Use `Allow always`, `Deny`,
`Access expired`, or a localized time summary such as
`Allowed · 7 days remaining`. For a timed grant, display days and hours or
hours and minutes, suppress zero parts, and round up to the next minute.
Show `Access expired` when the server confirms expiry, even if the device
clock is behind. The expired state can open the same menu without repairing
the provider connection. Mark a known permanent choice in the menu. For an
active or expired timed grant, show the effective state on the row and leave
the menu choices unselected.

Selecting `Allow always`, `Allow for 1h`, `Allow for 24h`, `Allow for 7d`,
or `Deny` applies to this member's chats and drafts throughout the active
workspace and displays the choice immediately (projecting remaining
duration from the current time for timed grants until confirmation supplies
the server's expiration) and shares that optimistic state with service
detail. Save silently in the background without inline saving text, row
height changes, or disabling other accounts, repair actions,
`Manage connectors`, Back, dismissal, or Send; execution still uses
confirmed access and current authorization, as in
[per-chat settings](composer.md#per-chat-settings). Consecutive selections
for the same account coalesce and save in order, settling only the
submitted write while preserving newer choices. A successful save confirms
that account's policy across chats, drafts, and service detail. Safe
recoverable failures follow
[bounded automatic retries](../shared/state-and-feedback.md#automatic-retries).
On rejection, exhausted retries or a lost response, use the same policy
invalidation and feedback as service detail. Show one
`Couldn’t confirm the access policy change.`
[Snackbar](../shared/state-and-feedback.md#snackbar-and-undo) owned by the open
picker. Place it outside a sheet or centered panel when there is room.
In full-screen compact panels or when there is insufficient room outside,
overlay it at the bottom of the panel body. Keep the account rows in place
while the Snackbar is visible.
After closing, report in the originating conversation or new-chat draft.
If the account is no longer available, invalidate and refresh the
service's account list and the overview; if policy access is denied, evict
that account's cached policy.

Keep the service overview, each service's accounts, and each account's member
policy in memory for the signed-in account and active workspace. Each entry
is valid for ten minutes after its own successful read or confirmed update.
Opening the picker from any chat or draft reuses fresh entries immediately.
Read only missing, invalidated or expired data. Coalesce in-flight reads
across visits. While the panel stays open, keep its displayed content.
On reentry after expiry, use first-read feedback for the expired portion.
A policy receipt updates only the affected account's policy lifetime. When
the overview reports a change in access alone, reuse the service's account
list and recheck the affected policy.
Connecting, repairing, renaming or disconnecting an account invalidates
the affected service data. Recheck an unknown policy in the open picker
or on reentry. Use the refreshed overview to scope new account reads. A denied read clears the affected cache,
including cached accounts and policies when service detail loses access.
Signing out or changing the signed-in account, workspace or membership
permissions discards the workspace cache.

Use normal read feedback with no usable data. Terminal refresh with
overview keeps the list and shows one panel Snackbar. Unavailable
policy state keeps readable accounts and the authorization entry
and explains the failure in the affected section.
Use the [Chat Options body transition](composer.md#chat-options-and-references)
between Options, the connector overview, and the account list. Back restores
the overview's scroll position and the originating connector row focus, then
returns through Chat Options to the input. Dismissing the panel returns
directly to the input, restoring draft, caret and keyboard.

## Acceptance scenarios

- Open Permissions from a connected service, a service without an account
  and the Chat Options service view. Verify editing eligibility, catalog-only
  reads for the unconnected service, focus restoration, and detail-pane
  navigation on wide screens.
- Cancel and commit predictive Back from clean and read-only permissions at
  each entry. Verify that cancel keeps permissions open and commit restores
  the opening row. Repeat with an edit and during Apply to verify the surface
  stays still and Back respects the discard confirmation or save lock.
- Search across names and descriptions, change a category and an individual
  rule, and verify the separate Other endpoints rule. Apply a timed change,
  switch it to permanent, and reset to defaults with and without an additional
  edit. Check a concurrent permission update, expiry, save failure and
  loss of the last account. Verify confirmation on discarding edits.
- Lose the response to an applied allow. Choose the previous deny or reset
  to the previous defaults. Verify Apply sends the choice and becomes
  unavailable once the service confirms it.
- Verify light and dark themes, 320dp at 200% font scale, and short and wide
  layouts. Check that long names wrap, the search and menus remain accessible,
  and Apply stays reachable with save feedback.
- Expand multiple categories and verify 12dp before each subsequent heading
  and the segmented gap between rules in a category. Open the category batch
  menu and the top app bar overflow, and verify that only the latter contains
  Reset to defaults.
- Fail a refresh with content loaded in regular and short windows. Verify the
  Snackbar overlays the bottom of the list without changing its bounds.
  Fail Apply and verify that the error wraps above the actions, the draft is
  retained and the pinned action position stays stable. Check the status
  height transition with motion enabled and its immediate update at zero.
- From a workflow, open `View connections` and return. Verify the connector
  slides in and reverses on Back, the workflow keeps its position, and focus
  returns to the opening control.

- Verify `Connected` above deduplicated `Recommended`, keyword search matching
  saved account names/identities, category filter, `Connected only` with an
  expired account, and clear on both widths and both themes. Load or fail the
  leading brand art and check stable title and row geometry.
- At 320dp and 200% font scale, navigate across the omnibox `FilterChip` strip
  to the trailing filter button and open the combined scope/category menu. Each
  focused chip stays fully visible outside the 16dp fade, and changing scope or
  category preserves the other filter and query.
- On a phone, open `Manage connectors` from a conversation and from New Chat.
  Check the push into the directory and into a connector detail. Return to
  the directory and verify the query, filters, list position and opening row.
  Cancel Back from the directory, then complete it and verify that Chat
  Options returns to the Connectors overview. Check toolbar Back, RTL,
  reduced motion, and the wide two-pane layout.
- Connect with browser, device code, and protected code input.
  Verify provider links use Custom Tabs. Fail the browser launch and verify
  the error stays in the authorization panel. Verify the current attempt
  receipt, expiry and cancellation. Reauthorize,
  rename and disconnect, including an unknown result and removing the
  final account. Reopen the picker and verify the affected service and accounts.
- Open a service, then revisit it in another chat and a new-chat draft
  within ten minutes. Verify the overview, accounts and policies appear
  without a loading placeholder or additional requests. Reopen after
  expiry and verify only expired entries reload. Switch workspaces and
  verify the new member's data is loaded.
- Change an account policy in both the chat picker and service detail,
  dismiss the picker, and send while the save is pending. Verify the chosen
  policy (including projected remaining duration for timed grants) displays
  immediately across chats, drafts, and service detail without inline
  saving text, row height shifts, or disabled sibling/panel actions
  (`Rename`, `Disconnect`, `Manage connectors`, Back, dismissal, and Send).
  Make consecutive selections on the same account while a save is pending
  and verify they coalesce to the latest choice. Reject a change and verify
  the prior policy remains when still authorized. Lose a response after a
  successful change. Verify the prior policy is unavailable until a fresh
  read, other accounts stay usable and a newer choice survives. Check one
  `Couldn’t confirm the access policy change.` Snackbar in the open panel or in the
  originating conversation, new-chat draft, or service detail after
  dismissal. With room above a phone sheet, verify the Snackbar appears
  above the account rows. In a full-screen picker or a sheet with
  insufficient outside space, verify the
  bottom overlay keeps the list position. Verify position and focus across
  Back and refresh feedback with a visible list.
- Compare single and multiple accounts in both themes and at 320dp and
  200% font scale. Verify the entire row opens the menu, long identifiers
  and policy labels can wrap, and an expired grant is distinguishable from
  a provider connection needing repair. Verify focus returns on Back from
  the menu and the account panel. On wide and short windows, verify popup
  scrolling and reachability of all five choices.

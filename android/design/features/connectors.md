# Connectors

Custom HTTP and MCP connector creation, editing, sharing, and deletion live in
[Custom connectors](custom-connectors.md).

## Catalog

Host the connector catalog inside the `Connectors` category of
[Workspace search](workspace-search.md) using the shared search bar (matching
service name, slug, custom connector targets, or saved account identifiers),
[segmented directory rows](../shared/components.md#tool-directories-and-actions),
and [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
Include user-managed custom HTTP and MCP connectors alongside built-in services
while excluding integration-managed custom connectors (such as Feishu) from the
catalog, search, and detail views. Refresh an open catalog once on foreground
return, and invalidate immediately after realtime connector or account-access
updates and account changes confirmed in conversations or mail review.

- Expose combined scope (`All` / `Connected only` / `Custom`) and built-in
  service category (`Any category` + sorted categories separated by a divider)
  inside the trailing `filter_list`
  [secondary-filter menu](../shared/components.md#search-bars-and-filters).
  Selecting `Custom` clears any category filter; selecting a category while on
  `Custom` switches scope to `All`.
- **Catalog header action:** Place a fixed `>= 48dp` header row at the top of
  the `Connectors` catalog (`+ New` trailing `TextButton` paired with the
  leading section heading, aligned to the `16dp` outer inset matching
  [Workflows](workflows.md#catalog-and-detail)), remaining reachable across
  loading, empty, failure, and content states (disabled when unavailable or
  while already creating; hidden only on zero keyword search matches).
- **Default `All` (unfiltered):** Show `Connected` services (built-in and
  confirmed user-managed custom connectors sorted by name, including expired,
  permission-update, and incomplete-setup accounts), then `Custom` (unconnected
  user-managed custom connectors sorted by name), above the curated
  `Recommended` group (filtered to workspace-available built-in services and
  deduplicated against `Connected`).
- **Searching or category-filtered in `All`:** Show matching `Connected`
  services above deduplicated discovery matches (`Discover` heading when both
  groups appear; unheaded when only discovery matches exist).
- **`Connected only`:** List only built-in and confirmed user-managed custom
  services with workspace accounts (built-in only when a category filter is
  active); confirmed empty shows `No accounts connected yet` with
  `Discover connectors` (resetting scope to `All`).
- **`Custom`:** List all user-managed custom connectors (see
  [Custom connectors](custom-connectors.md#catalog-and-detail-presentation)).

## Service detail and accounts

Display service purpose, linked accounts, `Permissions` navigation row (when a
built-in service has firewall rules; omitted for custom connectors), and
primary account action (`Connect account` for first account, `Add account`
thereafter). Direct opens from a workflow use
[250ms horizontal slide-over](../shared/motion.md#page-transitions-and-predictive-back).
Keep [notification switch failures](notifications.md#tap-routing-and-tray-sync)
in the open detail or Permissions pane, including while content is loading
or unavailable. Returning to the workflow dismisses that pane's Snackbar.

| Region                 | Specification                                                                                                                                                                                                                                                                  |
| ---------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Service mark and title | Catalog: `40 × 40dp` (`12dp` corners, `20dp` mark, `12dp` gap). Detail: `48 × 48dp` (`12dp` corners, `24dp` mark, `12dp` gap). Invert only brand marks designated for dark inversion; `150ms` fade on first load; reserve slot on error. Custom connector marks see [Custom connectors](custom-connectors.md#catalog-and-detail-presentation). |
| Detail groups          | `headlineSmall` title, `bodyLarge` description; separate accounts and permissions with `1dp` `OutlineVariant` border and `16dp` spacing (`8dp` above primary account action).                                                                                                  |
| Account row            | `bodyLarge` name, `bodyMedium` identifier and status (`4dp` gap), `24dp` trailing chevron. Use `Error` with text for `Reauthorization required`, `Permission update required`, `Setup incomplete`, and `Setup unavailable`.                                                    |

- **Account panel:** Shows distinct identifier, connection status (with urgent
  repair action above policy when attention is required: `Update permissions`,
  `Reauthorize`, or `Reconnect`), [Access policy row](#access-policy-row),
  divider, proactive `Reconnect` for healthy `Connected` accounts when
  supported, `Rename` (trimmed nonblank `<= 255` chars), and
  `Disconnect account` (shared destructive confirmation identifying the
  connection that chats and automations will lose, with the explicit chat
  selection count when positive). Removing the last account leaves service
  detail open.
- **Optimistic policy writes:** Selecting a policy displays immediately
  (projecting remaining duration for timed grants until server confirmation)
  and saves silently in the background without locking Rename, Disconnect,
  Back, or dismissal. Coalesce consecutive selections in order; on bounded
  failure or unknown outcome, revert only the failed write (invalidating stale
  policy if unknown). Show one Snackbar in the open panel or service detail.
  Use `Couldn’t save the access policy change.` for a known failure and
  `Couldn’t confirm the access policy change.` for an unknown outcome.

### Access policy row

Transparent Material 3 `ListItem` labeled `Access policy` opening the anchored
`244dp` menu (`24dp` trailing `expand_more`, restoring row focus on close).
Supporting text shows `Allow always`, `Deny`, `Access expired` (server-confirmed
expiry, still allowing menu changes without reconnecting), or localized time
remaining (`Allowed · 7 days remaining`, rounding up to the next minute).
Choices: `Allow for 1 hour`, `Allow for 24 hours`, `Allow for 7 days`,
`Allow always`, `Deny` (workspace-wide for this member; check-mark permanent
choices only, leaving menu items unchecked for active/expired timed grants).

## Firewall permissions

Child page with `Permissions` `TopAppBar`, `720dp` cap,
[250ms slide-over](../shared/motion.md#page-transitions-and-predictive-back),
and predictive Back when clean/read-only (discard confirmation when dirty;
saving locks exit). Any saved account enables editing (even if needing repair
or denied); without a saved account, read catalog defaults read-only with an
explanation that connecting an account enables editing.

- **Search & grouped list:** Shared local search filters names and descriptions
  into a flat list (shared empty state + `Clear search`). Otherwise show
  [segmented list groups](../shared/components.md#list-rows-and-segmented-lists)
  in catalog category order (omitting empty groups, trailing `Other` group),
  ordering rules by base name then suffix (`read` first), expanding a sole
  category and collapsing multiple categories, with effective group policy and
  a `48dp` `more_horiz` batch menu per group (`All permissions` header when
  uncategorized with `> 1` rule). Show `Other endpoints` in its own section
  outside named-rule batch actions when supported. Unify identical permission
  names across HTTP and MCP routes.
- **Draft staging & Apply:** Stage individual edits, batch edits, and
  top-bar-overflow `Reset to defaults` in one local draft (`Ask each time` for
  catalog default; localized remaining time for active grants). Pinned bottom
  `Cancel` / `Apply` (`1dp` divider; scrolls with content below `480dp` or
  `< 240dp` available height) with animated wrapping save-error status `8dp`
  above actions and refresh-failure Snackbars overlaid above the list.
- **Discard and return.** Discard edits immediately on confirmation. Keep the
  last displayed policies and `Apply` state visible on the non-interactive
  page as it slides away, unless access is lost. Reopening shows the current
  policies without the discarded edits.
- **Save semantics:** Enable `Apply` on difference from confirmed grants (or
  after an unconfirmed save so explicit resubmission remains possible). Show
  `Saving…` in place; normal saves patch changed rules only (preserving
  untouched expiries); staged resets replace with final non-default/timed
  rules (clearing even grants that matched defaults). Live permission changes
  invalidate caches and refresh open editors and approval cards in place while
  retaining remaining edits.

## Authorization

Connect, Add, Reconnect, Reauthorize, and Update permissions open one
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
headed by action, service, and known account name. Single methods open
directly; multiple built-in methods show `>= 56dp` whole-row `RadioButton`
choices; repairs use the account's original method. Custom connectors use the
same panel for `Custom OAuth app`, `Automatic`, `API authentication`, and
`No authentication` modes.

| Method                             | Interaction                                                                                                                                                                                                                                 |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Google Play Services authorization | For built-in Google authorization-code connectors when Play Services is available, launch native Google authorization directly from the panel and confirm via the server attempt receipt. Cancellation returns cleanly to idle; Play Services unavailability falls back automatically to browser authorization. |
| Native provider app authorization  | For built-in services supporting native mobile OAuth (such as Strava when installed), launch the provider app directly while keeping the registered HTTPS callback and granted-scope verification on the server, returning via verified App Link to confirm the original attempt receipt. Fall back automatically to browser authorization if the app is unavailable or fails to launch. |
| Browser authorization              | Open provider consent via [External links](../shared/layout-and-navigation.md#external-links) with native return via verified App Link (and custom-scheme recovery fallback); returning dismisses the Custom Tab and verifies only the original attempt receipt and confirmed account. |
| Device code                        | Selectable `titleLarge` monospace code (`8dp` gap) + `Continue to provider` (Custom Tabs); honor provider expiry and track one attempt.                                                                                                     |
| Returned code                      | Protected outlined field (trimmed `<= 4,096` chars, reserved supporting line, `Checking…`); clear temporary value on exit.                                                                                                                  |
| Manual setup                       | Required provider or custom fields (protected input for secrets, radio rows for configuration, `Configured` hints on custom reconnect); enable submit when required fields are filled. Custom secret fields wired into an HTTP Basic header template offer a compact `16dp`-chevron collapsible username/password helper (rejecting `:` in usernames and clearing drafts on direct secret edit or exit). |
| No sign-in                         | Confirm and verify connection inside the same panel.                                                                                                                                                                                        |

Guard duplicate verification, confirm only accounts tied to the attempt
receipt, surface failures (including browser launch failures and specific MCP
`Automatic` OAuth discovery, unsupported-authorization, registration,
unsafe-URL, temporary provider-unavailability, and binding-change failures,
keeping preflight failures retryable) inline in `Error` inside the panel/field,
and clear temporary secrets on completion, cancel, or exit.

### Post-connect account naming

When `Connect account` or `Add account` started from service detail (built-in
or custom, across all authorization methods) confirms a newly connected account
without a saved display name, replace the open
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
content in place as a
[same-level substep](../shared/motion.md#adaptive-panel-transitions) instead of
closing and reopening a modal:

- **Header and copy:** `Name your <connector> account` (`titleLarge`), optional
  confirmed account identifier (`bodyMedium` `OnSurfaceVariant`, omitted without
  blank space when absent), and `Optional. You can rename it anytime.`
  (`bodyMedium` `OnSurfaceVariant`).
- **Field and quick presets:** Auto-focused `OutlinedTextField` (`<= 255`
  characters, keyboard Done submits when valid, reserved supporting-text slot)
  followed by a wrapping row (`8dp` horizontal, `4dp` vertical) of six
  single-select `FilterChip` presets without leading check icons (`Primary`,
  `Secondary`, `Personal`, `Work`, `Customer`, `Company`) synchronized with
  trimmed input; tapping the active preset clears the field. Manual
  `Account → Rename` stays without preset chips.
- **Actions & skip:** Pinned `Skip` (`TextButton`) and width-locked `Save` /
  `Saving…` (filled `Button`). Disable `Save` when trimmed input is empty or
  exceeds `255` characters (`The account name exceeds the character limit of
  255.` for over-limit input; no required-field error when blank). `Skip`,
  Back, and outside dismissal close immediately without sending a rename.
- **Exclusions:** Skip for reconnect, reauthorize, or permission-update
  repairs, conversation authorization cards, mail draft recovery, and
  deduplicated authorizations resolving to an already-named account.
- **Saving & concurrent readbacks:** Follow
  [Editing and saving](../shared/state-and-feedback.md#editing-and-saving):
  lock dismissal while `Saving…`, keep IME open, show inline save errors
  (`Couldn’t save. Your changes are kept.`) without discarding edits, close
  silently if untouched when a confirmed remote name arrives, keep dirty edits
  with an updated baseline, and close cleanly on account deletion or access
  loss.

## Verification

- Verify `Connected`, unconnected `Custom`, and deduplicated `Recommended`
  ordering, scope/category filter interactions, and direct workflow round-trip.
- Verify optimistic policy coalescing, failure Snackbar routing, proactive
  reconnect, `Setup incomplete` / `Setup unavailable` statuses, account
  rename/disconnect, and all authorization methods (secret clearing, inline
  errors, native Google/Strava fallback to browser).
- Verify post-connect naming (in-place substep, six preset chips, exclusions,
  concurrent readbacks) and Firewall Permissions read-only vs. editable modes,
  category batch menus, `Reset to defaults`, and `320dp` / `200%` wrapping.
- Verify permission values and `Apply` during exit, reopening after discard,
  and Back while saving.

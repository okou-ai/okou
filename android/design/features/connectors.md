# Connectors

## Catalog

Host the connector catalog inside the `Connectors` category of
[Workspace search](workspace-search.md) using the shared search bar (matching
service name, slug, custom connector endpoint/prefix templates, or saved
account names/emails/usernames/IDs),
[segmented directory rows](../shared/components.md#tool-directories-and-actions),
and [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
Include user-managed custom HTTP and MCP connectors alongside built-in services
while excluding integration-managed custom connectors (such as Feishu) from the
catalog, search, and detail views. Refresh an open catalog once on foreground
return, and invalidate immediately after realtime `connector:changed` or
account-access events and account changes confirmed in conversations or mail
review.

- Expose combined scope (`All` / `Connected only` / `Custom`) and built-in
  service category (`Any category` + sorted categories separated by a divider)
  inside the trailing `filter_list`
  [secondary-filter menu](../shared/components.md#search-bars-and-filters).
  Selecting `Custom` clears any category filter; selecting a category while on
  `Custom` switches scope to `All`.
- **Default `All` (unfiltered):** Show `Connected` services (built-in and
  confirmed user-managed custom connectors sorted by name, including expired,
  permission-update, and incomplete-setup accounts), then `Custom` (unconnected
  user-managed custom connectors sorted by name), above the curated
  `Recommended` group (filtered to workspace-available built-in services and
  deduplicated against `Connected`).
- **Searching or category-filtered in `All`:** Show matching `Connected`
  services above deduplicated discovery matches (unconnected user-managed
  custom matches plus built-in discovery matches when no category is set;
  built-in category matches when a category is set; `Discover` heading when
  both groups appear; unheaded when only discovery matches exist).
- **`Connected only`:** List only built-in and confirmed user-managed custom
  services with workspace accounts (built-in only when a category filter is
  active); confirmed empty shows `No accounts connected yet` with
  `Discover connectors` (resetting scope to `All`).
- **`Custom`:** List all user-managed custom connectors (connected and
  unconnected, with connected status or protocol · target subtitle); confirmed
  empty shows `No custom connectors yet` with `Discover connectors` (resetting
  scope to `All`).

## Service detail and accounts

Display service purpose (or, for custom connectors, protocol + target summary
and concise workspace access label: `Only me`, `Workspace · Can view`, or
`Workspace · Can edit`), linked accounts, `Permissions` navigation row (when
a built-in service has firewall rules; omitted for custom connectors), and
primary account action (`Connect account` for first account, `Add account`
thereafter). Direct opens from a workflow use
[250ms horizontal slide-over](../shared/motion.md#page-transitions-and-predictive-back).

| Region                 | Specification                                                                                                                                                                                                                                                                                                                                   |
| ---------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Service mark and title | Catalog: `40 × 40dp` (`12dp` corners, `20dp` mark, `12dp` gap). Detail: `48 × 48dp` (`12dp` corners, `24dp` mark, `12dp` gap). Invert only brand marks designated for dark inversion; `150ms` fade on first load; reserve slot on error. Custom connectors render their validated PNG icon or deterministic monogram circle.                    |
| Detail groups          | `headlineSmall` title, `bodyLarge` description or custom protocol · target (`bodyMedium` access label when custom); separate accounts and permissions with `1dp` `OutlineVariant` border and `16dp` spacing (`8dp` above primary account action).                                                                                               |
| Account row            | `bodyLarge` name, `bodyMedium` identifier and status (`4dp` gap), `24dp` trailing chevron. Use `Error` with text for `Reauthorization required`, `Permission update required`, `Setup incomplete`, and `Setup unavailable`.                                                                                                                     |

- **Account panel:** Shows distinct identifier, connection status (with urgent
  repair action above policy when attention is required: `Update permissions`,
  `Reauthorize`, or `Reconnect`), [Access policy row](#access-policy-row),
  divider, proactive `Reconnect` for healthy `Connected` accounts when
  supported, `Rename` (trimmed nonblank `<= 255` chars), and
  `Disconnect account` (shared destructive confirmation explaining impact on
  chats and automations; removing the last account leaves service detail open).
- **Optimistic policy writes:** Selecting a policy displays immediately
  (projecting remaining duration for timed grants until server confirmation)
  and saves silently in the background without locking Rename, Disconnect,
  Back, or dismissal. Coalesce consecutive selections in order; on bounded
  failure or unknown outcome, revert only the failed write (invalidating stale
  policy if unknown) and show one `Couldn’t confirm the access policy change.`
  Snackbar in the open panel or service detail.
- **Custom connector sharing and deletion (creator only):** When viewing a
  user-managed custom connector created by the signed-in member
  (`access.owner == true`), expose a `More` (`more_horiz`, `48 × 48dp`)
  overflow menu as the trailing `TopAppBar` action on phone and trailing header
  action on wide two-pane layouts (omitted for non-owner viewers and editors).
  - *Share:* Opens a [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
    titled `Share <name>` with concise helper copy and three radio choices:
    `Only me`, `Workspace · Can view`, and `Workspace · Can edit`. Moving from
    a shared workspace role to `Only me` displays a polite warning that other
    members will lose access and their workflows may stop working. Enable
    `Save` only when the selection differs from the confirmed access mode, show
    inline errors on failure without discarding the selection (evicting the
    connector on `404` and refreshing stale ownership on `403`), and restore
    keyboard focus to the `More` trigger on save or dismiss.
  - *Delete:* Opens the [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
    titled `Delete <name>?` explaining irreversible removal of access and
    workspace members’ saved secrets (`Error` destructive confirm button,
    pending `Deleting…` state, inline errors on failure). Confirmed deletion
    removes the custom connector from the directory, `All` search, and overview,
    closes detail on phone (or clears selection to the empty placeholder on wide
    two-pane), and restores focus to the nearest surviving directory row or
    empty fallback.

### Access policy row

Transparent Material 3 `ListItem` labeled `Access policy` opening the anchored
`244dp` menu (`24dp` trailing `expand_more`, restoring row focus on close).
Supporting text shows `Allow always`, `Deny`, `Access expired` (server-confirmed
expiry, still allowing menu changes without reconnecting), or localized time
remaining (`Allowed · 7 days remaining`, rounding up to the next minute).
Choices: `Allow always`, `Allow for 1h`, `Allow for 24h`, `Allow for 7d`,
`Deny` (workspace-wide for this member; check-mark permanent choices only,
leaving menu items unchecked for active/expired timed grants).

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
same panel for `oauth`, `automatic`, `manual`, and `none` modes.

| Method                | Interaction                                                                                                                                                                                                                                                                                                                                                                                                        |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Browser authorization | Open provider consent via [External links](../shared/layout-and-navigation.md#external-links) with Android native return (`https://app.okou.ai/native/connector-authorization` App Link or `ai.okou.android://connector-authorization/<attemptId>` recovery); returning dismisses the Custom Tab and verifies only the original attempt receipt and confirmed account.                                             |
| Device code           | Selectable `titleLarge` monospace code (`8dp` gap) + `Continue to provider` (Custom Tabs); honor provider expiry and track one attempt.                                                                                                                                                                                                                                                                            |
| Returned code         | Protected outlined field (trimmed `<= 4,096` chars, reserved supporting line, `Checking…`); clear temporary value on exit.                                                                                                                                                                                                                                                                                         |
| Manual setup          | Required provider or custom fields (protected input for secrets, radio rows for configuration, `Configured` hints on custom reconnect); enable submit when required fields are filled. Custom secret fields referenced by a `Basic {{secrets.<key>}}` header injection offer a collapsible username/password Base64 helper (rejecting `:` in usernames and clearing drafts on direct secret edit or exit). |
| No sign-in            | Confirm and verify connection inside the same panel.                                                                                                                                                                                                                                                                                                                                                               |

Guard duplicate verification, confirm only accounts tied to the attempt
receipt, surface failures (including browser launch failures) inline in
`Error` inside the panel/field, and clear temporary secrets on completion,
cancel, or exit.

## Verification

- Verify `Connected`, unconnected `Custom`, and deduplicated `Recommended`
  ordering, `All` / `Connected only` / `Custom` scope and category interactions,
  integration-managed connector exclusion, account-identifier and target URL
  search, and direct workflow round-trip.
- Verify optimistic policy coalescing, failure Snackbar routing, proactive
  reconnect, `Setup incomplete` / `Setup unavailable` statuses, account
  rename/disconnect, custom connector detail (omitting `Permissions`), Basic
  Auth helper validation/encoding, owner-only custom connector `Share` (revoke
  warning, error retry, focus return) and `Delete` (directory/search eviction,
  phone exit and wide selection clear, focus restoration), realtime
  invalidation, and all authorization methods (including secret clearing and
  inline browser-launch errors).
- Verify Firewall Permissions read-only vs. editable modes, category batch
  menus vs. overflow `Reset to defaults`, staged apply/reset semantics,
  predictive Back vs. discard guard, and `320dp` / `200%` wrapping.

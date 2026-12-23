# Connectors

## Catalog

Host the connector catalog inside the `Connectors` category of
[Workspace search](workspace-search.md) using the shared search bar (matching
service name, slug, custom connector endpoint/prefix templates, or saved
account names/emails/usernames/IDs),
catalog cards (see [Catalog cards](#catalog-cards)),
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

### Catalog cards

Follow iOS `ComposerConnectorDirectory`. Each connector is a Material 3
`OutlinedCard` themed as iOS `OkouSurfaceStyle`: `card` fill, hairline
`border` edge, `20dp` corners, `8dp` apart on the `16dp` page edge. The whole
card opens the connector; a two-pane layout marks the open connector with the
`secondaryContainer` fill and selected semantics.

- Content: `16dp` leading, `6dp` trailing and `12dp` vertical padding, with
  `12dp` gaps. A `44dp` logo tile (iOS `OkouLogoTile`: `fillHover` fill,
  hairline edge, corners at 27 % of the tile) holds a `24dp` mark. Next comes
  the name in `bodyLarge` Medium on one line, then up to two `bodySmall`
  supporting lines: the description, or the custom protocol · target. Last,
  in a `48dp` column, is a `16dp` chevron (`trailingValue`) once the connector has
  an account, or a `20dp` plus while it has none. The mark only names the state:
  the whole card opens the connector either way.
- Connected state: words in `bodySmall`, with no dot. Use supporting text
  while the accounts work and the shared attention label (a `warning` glyph
  before ink words) when any account needs attention, as iOS's "Reconnect
  required".
- Section headings (`Connected`, `Custom`, `Recommended`, `Discover`) follow
  iOS `okouSectionHeader()`: `bodyMedium` Medium in `onSurface`, `8dp` above
  their cards, `20dp` above a following group.
- Loading shows three skeleton cards whose lines start where the real name does.
  Empty states use the shared empty layout with an outlined action.
- In-flow status notes follow iOS `OkouBanner`: a hairline outline at `16dp`
  corners, `12dp × 8dp` padding. A failed read is supporting text, never
  `Error`.

## Service detail and accounts

Display service purpose (or, for custom connectors, protocol + target summary
and concise workspace access label: `Only me`, `Workspace · Can view`, or
`Workspace · Can edit`), linked accounts, and the hero card's actions: `Connect` (filled amber) for the
first account or `Add account` (outlined) thereafter, and outlined
`Permissions` when a built-in service has firewall rules (omitted for custom
connectors). The layout follows iOS `ComposerConnectorDetail`. Direct opens from a workflow use
[250ms horizontal slide-over](../shared/motion.md#page-transitions-and-predictive-back).

| Region                 | Specification                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| ---------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Service mark and title | Catalog: `44 × 44dp` logo tile with a `24dp` mark. Detail: `64 × 64dp` logo tile with a `36dp` mark. Both tiles use iOS `OkouLogoTile`: `fillHover` fill, hairline edge, corners at 27 % of the tile. Invert only brand marks designated for dark inversion; `150ms` fade on first load; reserve slot on error. Custom connectors render their validated PNG icon or deterministic monogram circle using the registered [monogram typography](../shared/foundations.md#registered-typography-exceptions) and [categorical color palette](../shared/foundations.md#color-exceptions). |
| Hero card              | Material 3 `OutlinedCard` themed as iOS `OkouSurfaceStyle` (`card` fill, hairline `border`, `20dp` corners), `20dp` padding, centred, `12dp` between groups. Inside: the tile; the name in iOS Title 3 (`20sp` SemiBold) over the description or custom protocol · target and access label in `onSurfaceVariant` (`4dp` gap); then the actions, `8dp` below, side by side at equal widths `8dp` apart, stacked above `1.3×` font scale, each with a `16dp` glyph (`plug` for `Connect`, `plus` for `Add account`, `shield-check` for `Permissions`). A custom connector's overflow menu sits at the card's top end on wide layouts.                                                               |
| Accounts               | An `Accounts` heading (iOS `okouSectionHeader()`) `16dp` below the hero, shown only when accounts exist or their read is pending or failed. Below it, one card of the same style holds Material 3 list items with hairline dividers inset `16dp`.                                                                                                                                                                                                                                                                                                                                    |
| Account row            | Material 3 list item: `bodyLarge` name on one line; `bodySmall` identifier and status (`2dp` gap); trailing chevron. Use the shared attention label (a `warning` glyph before ink words) for `Reconnect required`, `Permission update required`, `Setup incomplete`, and `Setup unavailable`.                                                                                                                                                                                                                                                                                               |

- **Facts card:** After the accounts, once their read settles, a card of the same
  style lists `Status`, the full `Category` name, and `Sign in with`, as iOS
  `ComposerConnectorDetail.facts`: label leading, value trailing.
- **Account panel:** The account's actions are rows in grouped cards on the
  sheet's ground, without chevrons, the destructive one in red. Shows distinct identifier, connection status (with urgent
  repair action above policy when attention is required: `Update permissions`
  or `Reconnect`), [Access policy row](#access-policy-row),
  proactive `Reconnect` for healthy `Connected` accounts when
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
- **Custom connector editing, sharing, and deletion:** When viewing a
  user-managed custom connector that the signed-in member can edit (creators and
  workspace editors), expose a `More` (`⋮`, `ellipsis-vertical`, `48 × 48dp`) overflow menu
  as the trailing `TopAppBar` action on phone and trailing header action on wide
  two-pane layouts (omitted for non-owner viewers).
  - _Edit:_ Available to creators and workspace editors; pushes the full-pane
    [Custom connector editor](#custom-connector-editor) inside the detail host
    and restores keyboard focus to `More` on save or close.
  - _Share (creator only):_ Opens a [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
    titled `Share <name>` with concise helper copy and three radio choices:
    `Only me`, `Workspace · Can view`, and `Workspace · Can edit`. Moving from
    a shared workspace role to `Only me` displays a polite warning that other
    members will lose access and their workflows may stop working. Enable
    `Save` only when the selection differs from the confirmed access mode, show
    inline full-width status errors on failure without discarding the selection
    (removing the connector if it is no longer available and refreshing stale
    ownership if sharing permission was revoked), and restore keyboard focus to
    the `More` trigger on save or dismiss.
  - _Delete (creator only):_ Opens the [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
    titled `Delete <name>?` explaining irreversible removal of access and
    workspace members’ saved secrets (`Error` destructive confirm button,
    pending `Deleting…` state, inline errors on failure). Confirmed deletion
    removes the custom connector from the directory, `All` search, and overview,
    closes detail on phone (or clears selection to the empty placeholder on wide
    two-pane), and restores focus to the nearest surviving directory row or
    empty fallback.

## Custom connector editor

Full-pane adaptive editor (`720dp` cap, `TopAppBar`, scrollable form body +
pinned bottom `Cancel` / `Create` or `Save` action bar) opened from catalog
`+ New` (full screen on phone, right detail pane on wide two-pane) or detail
`More → Edit` (`250ms` push/pop inside the detail host). Clean Back returns
directly (with predictive Back); dirty edits confirm discard on Back and hub
navigation; saving locks exit.

- **Type & identity:** Choose `HTTP API` or `MCP · Streamable HTTP` on create
  (immutable on edit). Optional `56 × 56dp` icon picker (themed as the logo
  tile: `fillHover` fill, hairline edge, 27 % corners; system photo picker
  images only, accepting PNG, JPEG, or WebP up to `2 MB` and `32 × 32` to
  `4096 × 4096 px`, normalized into a square icon and removable; saving leaves
  an unchanged icon intact and clears a removed icon) and `Display name`
  (`<= 128` chars).
- **Routing:** Multiline `Allowed URL prefixes` (one HTTPS prefix per line;
  server invalid-prefix validation errors surface inline under the field, focus
  the field automatically, and clear on edit) for HTTP API; single-line
  `MCP server URL` for MCP.
- **Authentication:** `No authentication`, `API authentication`, `Automatic`
  (MCP only, defaulted when switching to MCP on create), or `Custom OAuth app`.
  - _API authentication:_ Dynamic `Header` / `Query parameter` injection rows
    (`Authorization` / `Bearer {{secret}}` default; target swap with
    `api_key` / `{{secret}}`; case-insensitive header and case-sensitive query
    duplicate detection; removing `{{secret}}` from all rows surfaces an inline
    error). Advanced multi-field or custom-key definitions created on web
    display a full-width read-only preservation notice and are preserved
    losslessly unless the authentication mode changes.
  - _Custom OAuth app:_ Authorization URL, Token URL, Client ID, Token endpoint
    authentication (`Client secret in request body`, `HTTP Basic authentication`,
    `None (public client)`), masked Client secret with visibility toggle
    (protected against screenshots while actively visible; cleared on close,
    save, auth-mode change, or switch to public client while surviving
    configuration changes; optional on edit to keep the saved secret when
    credentials and endpoints stay unchanged, otherwise displaying an inline
    re-entry prompt `Enter the client secret to save these OAuth changes.`),
    whitespace/newline Scopes, read-only workspace OAuth callback URL (on the
    `fillHover` code surface, hairline edge, `8dp` corners) with clipboard copy
    feedback, and compact inline collapsible `OAuth options`
    (`16dp` rotating chevron matching [Foundations](../shared/foundations.md#icons);
    `PKCE` locked to `S256` for public clients; optional `Resource`, `Audience`,
    `Access type`, `Prompt` while preserving any additional custom
    authorization parameters configured on the web).
- **Validation, save & concurrency:** Edited required or over-limit fields show
  inline supporting errors on blur (matching
  [Editing and saving](../shared/state-and-feedback.md#editing-and-saving)).
  Bordered status notices span the full available width. Injection rows, the
  open `OAuth options` group and the Basic Auth helper are field groups:
  Material 3 `OutlinedCard` with the `card` fill, hairline `border`, `16dp`
  corners, `12dp` padding and `12dp` between fields. The pinned
  `Cancel`/`Save` bar has no rule above it. Breaking edits to
  existing OAuth connectors confirm disconnecting existing workspace OAuth
  accounts before submitting, and edits refresh account overview and detail
  status after save. Failed creation shows
  `Couldn’t create this custom connector. Your draft is kept.`; failed edits
  show `Couldn’t save. Your changes are kept.`. Successful creation inserts the
  connector into the catalog and opens its detail screen (switching from
  `Connected only`, clearing any category filter, and clearing any active
  search keyword so the new connector remains reachable). Untouched open editors
  adopt newer confirmed readbacks without clobbering unchanged injection fields;
  dirty editors keep user edits while updating the comparison baseline; when the
  connector is no longer available or edit permission is revoked, the catalog
  and access state refresh cleanly and saving is disabled.

### Access policy row

Transparent Material 3 `ListItem` labeled `Access policy` opening the anchored
`244dp` menu (`16dp` `onSurfaceVariant` trailing `expand_more`, as iOS
`ConnectorAccountPolicyMenu`'s chevron, restoring row focus on close).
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
    into a flat list (shared empty state + outlined `Clear search`). The scope
  note above the list is `bodySmall` supporting text with a text `Reset` at the
  end of its row. The page and its top bar share the `GroupedBackground` ground. Otherwise show
  [segmented list groups](../shared/components.md#list-rows-and-segmented-lists)
  in catalog category order (omitting empty groups, trailing `Other` group),
  ordering rules by base name then suffix (`read` first), expanding a sole
  category and collapsing multiple categories (`16dp` `quietMark` fold
  chevron), with effective group policy and
  a `48dp` `⋮` (`ellipsis-vertical`) batch menu per group (`All permissions` header when
  uncategorized with `> 1` rule). Show `Other endpoints` in its own section
  outside named-rule batch actions when supported. Unify identical permission
  names across HTTP and MCP routes.
- **Draft staging & Apply:** Stage individual edits, batch edits, and
  `Reset` (every rule back to its default) in one local draft (`Ask each time` for
  catalog default; localized remaining time for active grants). Pinned bottom
  `Cancel` / `Apply` (no rule above, as iOS's bottom bar; scrolls with content below `480dp` or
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

Connect, Add, Reconnect, and Update permissions open one
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
headed by action, service, and known account name. Single methods open
directly; multiple built-in methods are one card of
choice rows with a trailing check (`OkouCheckRow`), as every single choice; repairs use the account's original method. Custom connectors use the
same panel for `Custom OAuth app`, `Automatic`, `API authentication`, and
`No authentication` modes.

| Method                             | Interaction                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Google Play Services authorization | For built-in Google `auth-code` connectors when Play Services is available, launch `Identity.getAuthorizationClient` offline access directly from the panel, exchange the returned `serverAuthCode` via the API callback, and confirm via the attempt receipt. User denial or cancellation returns cleanly to idle/retryable state; Play Services unavailability or misconfiguration falls back automatically to browser authorization.                                               |
| Strava app authorization           | For the built-in Strava connector when `com.strava` is installed, open `https://www.strava.com/oauth/mobile/authorize` directly in the Strava app (`FLAG_ACTIVITY_REQUIRE_NON_BROWSER` on API 30+), keep the registered HTTPS callback and full granted-scope verification on the API, and return via the existing verified App Link to confirm the original attempt receipt. If Strava is unavailable or fails to launch, start or fall back automatically to browser authorization. |
| Browser authorization              | Open provider consent via [External links](../shared/layout-and-navigation.md#external-links) with Android native return (`https://app.okou.ai/native/connector-authorization` App Link or `ai.okou.android://connector-authorization/<attemptId>` recovery); returning dismisses the Custom Tab and verifies only the original attempt receipt and confirmed account.                                                                                                                |
| Device code                        | Selectable `titleLarge` monospace code (`8dp` gap) + `Continue to provider` (Custom Tabs); honor provider expiry and track one attempt.                                                                                                                                                                                                                                                                                                                                               |
| Returned code                      | Protected outlined field (trimmed `<= 4,096` chars, reserved supporting line, `Checking…`); clear temporary value on exit.                                                                                                                                                                                                                                                                                                                                                            |
| Manual setup                       | Required provider or custom fields (protected input for secrets, radio rows for configuration, `Configured` hints on custom reconnect); enable submit when required fields are filled. Custom secret fields wired into an HTTP Basic header template offer a compact `16dp`-chevron collapsible username/password Base64 helper (rejecting `:` in usernames and clearing drafts on direct secret edit or exit).                                                                       |
| No sign-in                         | Confirm and verify connection inside the same panel.                                                                                                                                                                                                                                                                                                                                                                                                                                  |

Guard duplicate verification, confirm only accounts tied to the attempt
receipt, surface failures (including browser launch failures and specific MCP
`Automatic` OAuth discovery, unsupported-authorization, registration,
unsafe-URL, temporary provider-unavailability, and binding-change failures,
keeping preflight failures retryable) inline in `Error` inside the panel/field,
and clear temporary secrets on completion, cancel, or exit.

### Post-connect account naming

When `Connect account` or `Add account` started from service detail (built-in or
custom, across all authorization methods) confirms a newly connected account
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
  characters, `ImeAction.Done` submits when valid, reserved supporting-text
  slot) followed by a wrapping row (`8dp` horizontal, `4dp` vertical) of six
  single-select `FilterChip` presets without leading check icons (`Primary`,
  `Secondary`, `Personal`, `Work`, `Customer`, `Company`) synchronized with
  trimmed input; tapping the active preset clears the field. Manual
  `Account → Rename` remains unchanged without preset chips.
- **Actions and skip semantics:** Pinned `Skip` (`TextButton`) and width-locked
  `Save` / `Saving…` (filled `Button`). Keep `Save` disabled when trimmed input
  is empty or exceeds `255` characters (showing
  `The account name exceeds the character limit of 255.` for over-limit input
  with no required-field error when blank). `Skip`, Back, and outside dismissal
  close the panel immediately without sending a rename request, leaving the
  newly connected account available in service detail.
- **Exclusions:** Skip this substep for reconnect or
  permission-update repairs, conversation authorization cards or mail draft
  recovery, and deduplicated authorizations that resolve to an already-named
  account.
- **Saving, errors, and concurrent readbacks:** Follow
  [Editing and saving](../shared/state-and-feedback.md#editing-and-saving): lock
  dismissal while `Saving…` and retain the IME session, show inline save errors
  (`Couldn’t save. Your changes are kept.` or network error) without discarding
  the draft or preset selection, close silently when an untouched prompt
  receives a confirmed remote name, keep dirty edits with an updated comparison
  baseline when renamed elsewhere, and close cleanly if the account is deleted
  or loses access.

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
  invalidation, and all authorization methods (including secret clearing,
  inline browser-launch errors, and distinct retryable MCP `Automatic` OAuth
  failure messages across detail and conversation panels).
- Verify post-connect account naming across built-in and custom `Connect` /
  `Add` flows (in-place substep transition without modal teardown, identifier
  display vs. omission, six preset chips sync/toggle-clear, absence of presets
  in manual `Account → Rename`, empty-input disabled `Save` with zero-request
  `Skip`/Back, reconnect/conversation/deduplicated-account exclusions, inline
  save failure recovery, concurrent remote rename/deletion readbacks,
  recreation state retention, and `320dp` / `200%` / compact-height wrapping).
- Verify custom connector creation and editing across HTTP API and MCP
  Streamable HTTP (`No authentication`, `API authentication` with header/query
  injections, missing `{{secret}}` inline error, and advanced-definition
  preservation, `Automatic`, and `Custom OAuth app` with redirect copy,
  screenshot-protected and exit-cleared Client secret, optional secret retention
  vs. re-entry prompt, `16dp` `OAuth options` disclosure, and breaking-edit
  disconnect confirmation), catalog `+ New` reachability across empty/populated
  states, icon normalization and error states, inline invalid-prefix error with
  automatic field focus, on-blur inline validation, full-width status banners,
  draft/changes-kept save failure copy, owner vs. editor vs. viewer `More`
  gating, dirty Back and wide-hub discard guards, and `320dp` / `200%` wrapping.
- Verify the iOS-aligned look in light and dark:
  - catalog cards: `44dp` tile, `8dp` gaps, `16dp` edge, attention text in
    `warning`;
  - the detail hero card: `64dp` tile, Title 3 name, equal-width
    `Connect`/`Add account` and `Permissions`, stacked above `1.3×` font
    scale;
  - the accounts card, with inset hairline dividers;
  - no red on a failed read.
- Verify Firewall Permissions read-only vs. editable modes, category batch
  menus vs. the scope row's `Reset`, staged apply/reset semantics,
  predictive Back vs. discard guard, and `320dp` / `200%` wrapping.

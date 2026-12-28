# Connectors

Custom HTTP and MCP connector creation, editing, sharing, and deletion live in
[Custom connectors](custom-connectors.md).

## Catalog

Connector discovery and workspace account status share a common catalog model
across mobile platforms: built-in services carry stable English category IDs
mapped to shared short category names (used in category filter chips/menus) and
full category names (used on service detail), with unknown IDs falling back to
capitalized readable titles. Integration-managed custom connectors (such as
Feishu) are excluded from the catalog, search, and detail views.

### Platform differences (Catalog)

- **Android:**
  - Hosted inside the `Connectors` category of
    [Workspace search](workspace-search.md) using the shared search bar
    (matching service name, slug, custom connector targets, or saved account
    identifiers), catalog cards (see [Catalog cards](#catalog-cards)), and the
    [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
    Includes user-managed custom HTTP and MCP connectors alongside built-in
    services. Refreshes an open catalog once on foreground return, and
    invalidates immediately after realtime connector or account-access updates
    and account changes confirmed in conversations or mail review.
  - Exposes combined scope (`All` / `Connected only` / `Custom`) and built-in
    service category (`Any category` + sorted categories separated by a divider)
    inside the trailing `list-filter`
    [secondary-filter menu](../shared/components.md#search-bars-and-filters).
    Selecting `Custom` clears any category filter; selecting a category while on
    `Custom` switches scope to `All`.
  - **Catalog header action:** Places a fixed `>= 48dp` header row at the top of
    the `Connectors` catalog (`+ New` trailing `TextButton` paired with the
    leading section heading, aligned to the `16dp` outer inset matching
    [Workflows](workflows.md#catalog-and-detail)), remaining reachable across
    loading, empty, failure, and content states (disabled when unavailable or
    while already creating; hidden only on zero keyword search matches).
  - **Default `All` (unfiltered):** Shows `Connected` services (built-in and
    confirmed user-managed custom connectors sorted by name, including expired,
    permission-update, and incomplete-setup accounts), then `Custom`
    (unconnected user-managed custom connectors sorted by name), above the
    curated `Recommended` group (filtered to workspace-available built-in
    services and deduplicated against `Connected`).
  - **Searching or category-filtered in `All`:** Shows matching `Connected`
    services above deduplicated discovery matches (`Discover` heading when both
    groups appear; unheaded when only discovery matches exist).
  - **`Connected only`:** Lists only built-in and confirmed user-managed custom
    services with workspace accounts (built-in only when a category filter is
    active); confirmed empty shows `No accounts connected yet` with
    `Discover connectors` (resetting scope to `All`).
  - **`Custom`:** Lists all user-managed custom connectors (see
    [Custom connectors](custom-connectors.md#catalog-and-detail-presentation)).
- **iOS:**
  - Accessed from two entry points:
    1. **Settings → Connections → `Connectors`:** Pushed inside
       [Settings](settings.md#settings-layout) with a `48pt` segmented control
       pinned at the top switching between `Connected` and `Discover`, paired
       with system search (`Find connectors`), pull-to-refresh, and foreground
       refresh. `Connected` lists built-in services with saved workspace
       accounts split into `Needs attention` (showing warning
       `Reconnect required`) and `Connected` (showing the trailing account
       count), with empty copy `No connectors yet` (or `No connectors found` on
       empty search — note copy difference from Android's
       `No accounts connected yet`). `Discover` shows a horizontal `36pt`
       short-name category chip rail (`All` plus sorted categories) above
       discovery cards where tapping the card opens service detail and tapping
       the trailing `32pt` `+` button connects directly.
    2. **Composer `+` → `Connectors` modal sheet:** Opened from the composer add
       sheet (displaying a `Confirm settings` + warning `circle-alert` badge on
       the row while a connector write remains uncertain). Lists connected
       built-in and custom services (`Services` section, using `plug` fallback
       for built-in and `puzzle` fallback for custom; local `Find connectors`
       search appears above 20 services or when active), a trailing
       `Add connectors` row pushing `Discover`, and a `Cloud Browser` row
       (`globe` icon) below `Services`. New and existing chats show
       `Available in this workspace` or
       `Unavailable in this workspace` as read-only detail. Users approve
       [browser requests](conversation-cards.md#cloud-browser-authorization-and-usage-resets)
       in the conversation. Tapping a connected service opens chat-scoped
       account policies with links to `Permissions` (`sliders-horizontal`)
       and `Manage accounts` (`users`).

### Catalog cards

Both platforms render connector discovery cards on the platform card surface
(borderless `CardFill` on Android; `Card` with `0.5pt` `Border` hairline on
iOS) at `20`-unit corners (`8`-unit gap, `16`-unit leading, `6`-unit trailing,
and `12`-unit vertical padding, `12`-unit internal gaps) with a `44`-unit logo
tile (`FieldFill` on Android, `state-hover` with `0.5pt` `Border` hairline on
iOS; corners at `27%` of the tile, `24`-unit mark, dark-mode inversion only
when flagged by metadata, `plug` fallback for built-in services or `puzzle` for
custom connectors), the single-line medium name, and up to two muted supporting
lines (description, custom protocol · target, or connected/attention status).

- **Android:** Each connector is a borderless Material 3 `Card` on the `16dp`
  page edge. The whole card opens the connector; a two-pane layout marks the
  open connector with the `SecondaryContainer` fill and selected semantics. The
  name uses `bodyLarge` Medium on one line over up to two `bodySmall` supporting
  lines (description or custom protocol · target). In a trailing `48dp` column,
  show a `16dp` chevron (`TrailingValue`) once the connector has an account, or
  a `32dp` `TonalFill` rounded square (`8dp` corners) holding a `16dp` muted
  `plus` glyph while it has none; the mark only names the state, and the whole
  card opens the connector either way.
  - _Connected state:_ Words in `bodySmall`, with no dot. Use supporting text
    while the accounts work and the shared attention label (a `triangle-alert`
    glyph before ink words) when any account needs attention (such as
    `Reconnect required`).
  - _Section headings:_ `Connected`, `Custom`, `Recommended`, and `Discover` use
    the shared section header style (`bodyMedium` Medium in `OnSurface`, `8dp`
    above their cards, `20dp` above a following group).
  - _Loading, empty, and banners:_ Loading shows three skeleton cards whose
    lines start where the real name does. Empty states use the shared empty
    layout with a tonal action. In-flow status notes use the shared banner style
    (`TonalFill` card at `16dp` corners, `12dp × 8dp` padding). A failed read is
    supporting text, never `Error`.
- **iOS:** In `Discover`, connected cards replace the description with
  `Connected` and show a trailing `16pt` `chevron-right` disclosure chevron
  inside the card link; unconnected cards separate the trailing `32pt` outlined
  `+` square (`8pt` corners, `16pt` `plus` glyph) from the card link so tapping
  `+` starts authorization directly while tapping the card opens service detail.
  Loading renders directory skeletons; empty keyword searches render the shared
  `No results` / `Try another search.` empty state; read failures use the shared
  muted load-error row with `Refresh`.

## Service detail and accounts

Service detail displays the connector's purpose, linked accounts, facts, and
hero actions: `Connect` (compact primary filled amber, `plug` glyph) for the
first account or `Add account` (compact secondary—tonal on Android, outline on
iOS—`plus` glyph) thereafter, and secondary `Permissions` (`shield-check`
glyph) when a built-in service exposes firewall rules (omitted for custom
connectors).

| Region                 | Specification                                                                                                                                                                                                                                                                                                                                                                                                                            |
| ---------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Service mark and title | Catalog: `44 × 44` logo tile with a `24` mark. Detail: `64 × 64` logo tile with a `36` mark. Both tiles use `FieldFill` on Android (or `state-hover` with `0.5pt` `Border` hairline on iOS) with corners at `27%` of the tile. Invert only brand marks designated for dark inversion; reserve slot on error (`150ms` fade on first load on Android; `plug` / `puzzle` fallback on iOS). Custom connector marks see [Custom connectors](custom-connectors.md#catalog-and-detail-presentation). |
| Hero card              | Platform card surface (borderless `CardFill` on Android; `Card` with `0.5pt` `Border` hairline on iOS; `20` corners, `20` padding, centered, `12` between groups). Inside: the `64` tile; the name in `Title 3` (`20` SemiBold) over the muted description (`4` gap; text-selectable on iOS); then the actions `8` below (`Connect` primary amber or `Add account` secondary, plus secondary `Permissions` when applicable), each with a `16` glyph (`plug`, `plus`, `shield-check`). |
| Facts card             | Platform card surface (borderless `CardFill` on Android; `Card` with `0.5pt` `Border` hairline on iOS) listing `Status` (`Connected` / `Not connected`), the full `Category` name, and `Sign in with`: label leading, value trailing.                                                                                                                                                                                                                        |
| Account management     | Supports `Reconnect`, `Rename` (trimmed nonblank `<= 255` characters; blank clears custom display name on iOS), destructive disconnect with confirmation showing explicit chat-selection count (when positive on Android; always shown including `0` on iOS), and workspace-wide member access policies (`Allow for 1 hour`, `Allow for 24 hours`, `Allow for 7 days`, `Allow always`, `Deny`). Removing the last account leaves service detail open. |

### Platform differences (Service detail and accounts)

- **Android:**
  - Reserve the action area in the loading card below the service description.
    Size the account action for both `Connect` and `Add account` at the current
    text scale and width. When the buttons stack, keep `Permissions` in place
    while the account list loads. If the full card placeholder was already
    visible, keep the account placeholder visible as the details arrive.
  - Direct opens from a workflow use
    [360ms horizontal slide-over](../shared/motion.md#page-transitions-and-predictive-back).
    Keep
    [notification switch failures](notifications.md#tap-routing-and-tray-sync)
    in the open detail or Permissions pane, including while content is loading
    or unavailable. Returning to the workflow dismisses that pane's Snackbar.
  - **Hero actions:** Equal-width buttons `8dp` apart, stacking above `1.3×`
    font scale (`Connect` filled primary amber, `Add account` tonal,
    `Permissions` tonal). `Permissions` appears whenever a built-in service
    has firewall rules, even before an account is connected (opening read-only
    preview).
  - **Accounts card:** An `Accounts` section header sits `16dp` below the hero,
    shown only when accounts exist or their read is pending or failed. Below it,
    one `CardFill` card holds Material 3 `ListItem` rows with hairline dividers
    inset `16dp`: `bodyLarge` name on one line, `bodySmall` identifier and
    status (`2dp` gap), and trailing chevron. Use the shared attention label (a
    `triangle-alert` glyph before ink words) for `Reconnect required`,
    `Permission update required`, `Setup incomplete`, and `Setup unavailable`.
    The `Facts` card follows the accounts card once the read settles.
  - **Account panel:** Tapping an account row opens the shared adaptive panel
    whose actions sit in grouped cards on the sheet's ground without chevrons,
    with the destructive action in `Error` red. Shows distinct identifier,
    connection status (with urgent repair action above policy when attention is
    required: `Update permissions` or `Reconnect`),
    [Access policy row](#access-policy-row), proactive `Reconnect` for healthy
    `Connected` accounts when supported, `Rename`, and `Disconnect account`.
    For `Rename`, trim ECMAScript whitespace and require 1–255 Unicode code
    points. Enable `Save` only for a valid change from the trimmed account label.
  - **Disconnect confirmation:** Identify the connection that chats and
    automations will lose. Check usage when the dialog opens, on foreground
    return and on a realtime refresh affecting that account. Replace the
    previous count with `Checking account usage…` during each check. On
    failure, show `Couldn’t check where this account is used.` or the network
    error in the dialog. Keep Cancel available and `Disconnect account`
    disabled until the check succeeds for that account. A confirmed zero
    allows disconnect without a count line. Show positive counts before
    accepting confirmation. If a chat selection changes during a custom
    account disconnect and the service rejects it, check usage again before
    allowing another attempt. Only the user can retry the disconnect.
  - **Optimistic policy writes:** Selecting a policy displays immediately
    (projecting remaining duration for timed grants until server confirmation)
    and saves silently in the background without locking Rename, Disconnect,
    Back, or dismissal. Coalesce consecutive selections in order; on bounded
    failure or unknown outcome, revert only the failed write (invalidating stale
    policy if unknown). Show one Snackbar in the open panel or service detail:
    `Couldn’t save the access policy change.` for a known failure and
    `Couldn’t confirm the access policy change.` for an unknown outcome.
- **iOS:**
  - **Hero actions:** Compact primary `Connect` or outline `Add account` paired
    with outline `Permissions` only once the connector has a connected account
    and exposes firewall permissions.
  - **Compact management card & pushed `Manage accounts`:** When the service has
    accounts, shows one compact card between the hero and `Facts` containing a
    conditional warning `Reconnect required` + `Reconnect` row (reconnecting
    directly when one account needs attention, or opening `Manage accounts` when
    multiple do) and a `Manage accounts` (`users` icon, account count, chevron)
    row that pushes a paginated (`Load more`), searchable (`Find accounts`,
    enabled above 6 accounts) `Manage accounts` list.
  - **Account sections & blocking writes:** Inside `Manage accounts`, each
    account renders in its own grouped section with a trailing `ellipsis` menu
    (`Reconnect`, `Rename` native alert `<= 255` chars, destructive
    `Disconnect` opening a medium-detent `Disconnect account?` sheet displaying
    `"<N> chats use this account."` — note copy difference from Android's
    `Disconnect account`), a conditional `Reconnect required` + `Reconnect` row,
    and an inline `Allow` / `Deny` policy menu. Policy writes block while
    awaiting server confirmation rather than using optimistic coalescing.
  - **`Facts` & `Connection methods`:** `Facts` shows a green `check` beside
    `Connected`. When a service offers more than one authorization method, a
    `Connection methods` card below `Facts` lists each method's label and
    description.

### Access policy row

- **Android:** Transparent Material 3 `ListItem` labeled `Access policy` opening
  the anchored `244dp` menu (`16dp` `OnSurfaceVariant` trailing `chevron-down`,
  restoring row focus on close). Supporting text shows `Allow always`, `Deny`,
  `Access expired` (server-confirmed expiry, still allowing menu changes without
  reconnecting), or localized time remaining (`Allowed · 7 days remaining`,
  rounding up to the next minute). Choices: `Allow for 1 hour`,
  `Allow for 24 hours`, `Allow for 7 days`, `Allow always`, `Deny`
  (workspace-wide for this member; check-mark permanent choices only, leaving
  menu items unchecked for active/expired timed grants).
- **iOS:** Inline trailing `Allow` / `Deny` menu button (`chevron-down`) with a
  compact duration cue (`<1h`, `Nh`, `Nd`, `Always`, or `Expired`) inside each
  account row on both `Manage accounts` and the composer chat-account page.
  Offers the same five choices (`Allow for 1 hour`, `Allow for 24 hours`,
  `Allow for 7 days`, `Allow always`, divider, `Deny`) scoped workspace-wide
  (`Applies across your chats.`).

## Firewall permissions

Firewall permissions let members configure per-operation `Allow` / `Deny` rules
for built-in connectors across chats and accounts, supporting local search,
catalog category ordering (omitting empty groups with a trailing `Other` group),
a local staged draft, `Reset` back to catalog defaults, and a pinned bottom
`Cancel` / `Apply` bar.

### Platform differences (Firewall permissions)

- **Android:**
  - Keep the search field above the scope row and segmented permission
    placeholders during the first read. Once account access is known, reserve
    the full height of the localized scope note, including any lines that
    wrap beside the reset button. For editable permissions, reserve
    the row menu chevrons, reset action and footer with inert placeholders
    in the same positions as the actions. Omit them for read-only access.
    If the read fails, keep the field disabled above the failure message.
  - Child page with `Permissions` `TopAppBar`, `720dp` cap,
    [360ms slide-over](../shared/motion.md#page-transitions-and-predictive-back),
    and predictive Back when clean/read-only (discard confirmation when dirty;
    saving locks exit). Any saved account enables editing (even if needing
    repair or denied); without a saved account, read catalog defaults read-only
    with the explanation `Connect an account to edit these permissions.`.
  - **Search & grouped list:** Shared local search (`Search permissions`)
    filters names and descriptions into a flat list (shared empty state + tonal
    `Clear search`). The scope note above the list is `bodySmall` supporting
    text with a text `Reset` at the end of its row. The page and its top bar
    share the `GroupedBackground` ground. Otherwise show
    [segmented list groups](../shared/components.md#list-rows-and-segmented-lists)
    in catalog category order (omitting empty groups, trailing `Other` group),
    ordering rules by base name then suffix (`read` first), expanding a sole
    category and collapsing multiple categories (`16dp` `QuietMark` fold
    chevron), with effective group policy and a `48dp` `⋮` (`ellipsis-vertical`)
    batch menu per group (`All permissions` header when uncategorized with `> 1`
    rule). Show `Other endpoints` in its own section outside named-rule batch
    actions when supported. Unify identical permission names across HTTP and MCP
    routes.
  - **Draft staging & Apply:** Stage individual edits (`Allow for 1 hour`,
    `Allow for 24 hours`, `Allow for 7 days`, `Allow always`, or `Deny`), batch
    edits, and `Reset` (every rule back to its default) in one local draft
    (`Ask every time` displays the read-only catalog default; localized
    remaining time displays active grants). Pinned bottom `Cancel` / `Apply` (no
    rule above; scrolls with content below `480dp` or `< 240dp` available
    height) with animated wrapping save-error status `8dp` above actions and
    refresh-failure Snackbars overlaid above the list.
  - **Discard and return:** Discard edits immediately on confirmation. Keep the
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
- **iOS:**
  - Hidden until at least one account is connected for the service (no read-only
    preview without an account). Pushed as a grouped `Permissions` page with a
    native search bar (`Find permissions` — note copy difference from Android's
    `Search permissions`) and a pinned `Cancel` / `Apply` bar at the bottom.
  - Top row shows `"<connector> · All chats and accounts"` with a trailing
    `Reset` button guarded by a `"Reset permissions?"` / `"Apply to save."`
    destructive confirmation alert.
  - Below the header sits a controls section with an `Allow for` duration picker
    (`1 hour`, `24 hours`, `7 days`, `Always`) applied to staged allows and a
    `Set all permissions` batch menu (`Allow all`, `Deny all`).
  - Categories render as navigation rows showing their aggregate summary
    (`Allow`, `Deny`, `Ask`, or `Mixed`) and push dedicated category subpages
    with a `Set category` batch menu (`Allow all`, `Deny all`, footer
    `"Apply on the Permissions page to save."`) above individual permission
    rows (which show `Ask`, `Allow`, or `Deny`). Unknown endpoints render under
    an `Unknown operations` section (note copy difference from Android's `Other
    endpoints`).
  - Individual rule menus offer `Allow` and `Deny` (applying the top `Allow for`
    duration to staged allows, whereas Android rule menus expose the four allow
    durations plus `Deny` directly; neither platform offers per-rule `Ask every
    time`, and both use `Reset` to return to defaults). Closing via `Cancel` or
    Back discards staged changes silently without a discard confirmation alert.

## Authorization

Both platforms verify connector authorization strictly through server attempt
receipts, guard against duplicate verification, confirm only accounts tied to
the active attempt receipt, surface failures inline in `Error` / destructive red
inside the authorization flow, and clear temporary secrets on completion,
cancel, or exit.

| Method                             | Shared & platform interaction                                                                                                                                                                                                                                                                                                                                                                              |
| ---------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Google Play Services authorization | **Android only:** For built-in Google authorization-code connectors when Play Services is available, launch native Google authorization directly from the panel and confirm via the server attempt receipt. Cancellation returns cleanly to idle; Play Services unavailability falls back automatically to browser authorization.                                                                             |
| Native provider app authorization  | For built-in services supporting native mobile OAuth (Strava on Android; **Strava, TikTok, and Dropbox** on iOS when installed/configured), launch the provider app directly while keeping callback and granted-scope verification on the server, returning via verified App Link / Universal Link or registered callback scheme to confirm the original attempt receipt. Fall back automatically to browser authorization if the app is unavailable or fails to launch. |
| Browser authorization              | Open provider consent via [External links](../shared/layout-and-navigation.md#external-links) (Chrome Custom Tabs with verified App Link and custom-scheme recovery fallback on Android; user's default external browser via the system URL handler on iOS) and verify only the original attempt receipt and confirmed account on return.                                                                      |
| Device code                        | Selectable verification code (`titleLarge` monospace with `8dp` gap and `Continue to provider` on Android; `Verification code` row and `Open authorization page` on iOS); honor provider expiry and track one attempt.                                                                                                                                                                                      |
| Returned / external code           | Protected code input (`Confirm code`, trimmed `<= 4,096` chars, reserved supporting line, `Checking…` on Android; `Authorization code` secure field with `Submit code` / `Submitting code…` on iOS); clear temporary value on exit.                                                                                                                                                                          |
| Manual setup                       | Required provider or custom fields (protected input for secrets, option pickers / radio rows for configuration); enable submit when required fields are filled. Android also supports `Configured` hints on custom reconnect and a compact `16dp`-chevron collapsible username/password helper for HTTP Basic header templates (rejecting `:` in usernames and clearing drafts on direct secret edit or exit). |
| No sign-in                         | Confirm and verify connection inside the same panel/flow.                                                                                                                                                                                                                                                                                                                                                  |

### Platform differences (Authorization)

- **Android:**
  - While built-in authorization is pending, keep the last confirmed account
    data visible. On cancellation, refresh the overview and the selected
    service's account list once each if their reads were interrupted or
    deferred. Resume only for the current selection when the screen is active.
  - Connect, Add, Reconnect, and Update permissions open one
    [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
    headed by action, service, and known account name. Single methods open
    directly; multiple built-in methods are one card of single-choice rows with
    a trailing check, as in other single-choice panels; repairs use the account's
    original method. Custom connectors use the same panel for
    `Custom OAuth app`, `Automatic`, `API authentication`, and
    `No authentication` modes.
  - For built-in methods that collect credentials, show the labeled fields
    first. Empty fields show `Required` or `Optional` alongside any provider
    example. Keep the focused field in view above the actions when the keyboard
    opens. Place the numbered guide in a collapsed `Setup instructions` row
    below the fields. Keep edits when toggling it, and start collapsed on a
    different method. Methods without manual fields show their guidance
    directly. Preserve step breaks and inline emphasis. Only absolute HTTP(S)
    links without credentials open via
    [External links](../shared/layout-and-navigation.md#external-links).
  - If the authorization panel closes while account verification continues,
    return keyboard focus to `Connect` or `Add account` when it becomes
    available again, unless the user has moved to another control.
  - Browser OAuth uses Chrome Custom Tabs. Only a matching verified App Link
    can supply a return ticket. A custom-scheme link can wake a receipt check.
    The initiating session keeps a separate proof in memory for each start,
    submits the ticket or Google SDK result once, then reads the matching
    account receipt. Switching workspace, cancellation, expiry or exit clears
    the proof. An unavailable provider app starts a fresh browser attempt.
  - Surface failures (including browser launch failures and specific MCP
    `Automatic` OAuth discovery, unsupported-authorization, registration,
    unsafe-URL, temporary provider-unavailability, and binding-change failures,
    keeping preflight failures retryable) inline in `Error` inside the
    panel/field.
- **iOS:**
  - Skips the authorization sheet entirely for single-method browser OAuth
    without manual inputs, start options, connect notices, or native
    provider-app support (launching authorization directly). Otherwise presents
    a medium/large `Connect service` (or `Account` for member approval) form
    sheet with method picker, manual fields, start-option pickers, and inline
    notices (no collapsible `Setup instructions` accordion).
  - Launches browser OAuth in the user's default external browser via the system
    URL handler (never an in-app authentication session; an in-app Safari view
    is used only for managed-only web fallbacks).
  - **Strava** uses the same Universal Link ticket as browser OAuth.
    **TikTok and Dropbox** return provider results directly. The initiating
    session completes the registered mode with its in-memory proof and checks
    the exact attempt receipt before reporting success. A bare attempt link
    can only refresh the receipt. The browser needs no Okou login.
    An unavailable provider app starts a fresh browser attempt. Cancellation
    ends the flow. Clear proof on completion, expiry (ten minutes), exit or
    workspace change.
  - Copy differences vs. Android: `Submit code` (iOS) vs. `Confirm code`
    (Android), and `Open authorization page` (iOS) vs. `Continue to provider`
    (Android).

### Post-connect account naming

Currently implemented on Android. When `Connect` or `Add account`
started from service detail (built-in or custom, across all authorization
methods) confirms a newly connected account without a saved display name,
replace the open
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
content in place as a
[same-level substep](../shared/motion.md#adaptive-panel-transitions) instead of
closing and reopening a modal:

- **Header and copy:** `Name your <connector> account` (`titleLarge`), optional
  confirmed account identifier (`bodyMedium` `OnSurfaceVariant`, omitted without
  blank space when absent), and `Optional. You can rename it anytime.`
  (`bodyMedium` `OnSurfaceVariant`).
- **Field and quick presets:** Auto-focused `OutlinedTextField` (keyboard
  Done submits when valid, reserved supporting-text slot)
  followed by a wrapping row (`8dp` horizontal, `4dp` vertical) of six
  single-select `FilterChip` presets without leading check icons (`Primary`,
  `Secondary`, `Personal`, `Work`, `Customer`, `Company`) synchronized with
  trimmed input; tapping the active preset clears the field. Manual
  `Account → Rename` stays without preset chips.
- **Actions & skip:** Pinned `Skip` (`TextButton`) and width-locked `Save` /
  `Saving…` (filled `Button`). Trim ECMAScript whitespace. Disable `Save` when
  the result is empty, matches the trimmed saved display name or exceeds
  255 Unicode code points (`The account name exceeds the character limit of
  255.` for over-limit input; no required-field error when blank). `Skip`, Back,
  and outside dismissal close immediately without sending a rename.
- **Exclusions:** Skip for reconnect or permission-update repairs, conversation
  authorization cards, mail draft recovery, and deduplicated authorizations
  resolving to an already-named account.
- **Saving & concurrent readbacks:** Follow
  [Editing and saving](../shared/state-and-feedback.md#editing-and-saving): lock
  dismissal while `Saving…`, keep IME open, show inline save errors
  (`Couldn’t save. Your changes are kept.`) without discarding edits, close
  silently if untouched when a confirmed remote name arrives, keep dirty edits
  with an updated baseline, and close cleanly on account deletion or access
  loss.

## Verification

- On Android, check cold detail and permissions opens. The search field stays
  in place and no placeholder can change permissions or connect an account.
  On a cold open, let the details arrive while accounts are still loading.
  Check that the action placeholder stays visible until the account result.
  At `320dp` with large text, delay the account response and check the bounds
  of `Permissions` before and after both empty and populated results.
  Delay the account response and then the grants. Check that the rows stay
  visible while the editor waits and that the pinned footer keeps its position.
  On a narrow screen with large text, check that the first group stays in
  place when the scope note appears.
- Verify shared detail hero presentation in light and dark on both Android and
  iOS: `64` logo tile, `Title 3` name, primary filled amber `Connect` vs.
  secondary `Add account` and `Permissions` (tonal on Android, outline on iOS),
  `Facts` card
  (`Status`, full `Category`, `Sign in with`), and no red on failed reads.
- Verify account management on both platforms: `Reconnect`, `Rename` (`<= 255`
  chars), destructive disconnect showing explicit chat-selection count (when
  positive on Android; always shown including `0` on iOS), workspace-wide member
  access policies (`Allow for 1 hour`, `24 hours`, `7 days`, `Allow always`,
  `Deny`), and all authorization methods (receipt verification, secret clearing,
  inline errors, native provider app fallback to browser).
- On Android, verify that a failed usage check after a confirmed zero blocks
  disconnect, the open dialog recovers with the updated count, and changing
  accounts never transfers confirmation.
- On Android: verify `Connected`, unconnected `Custom`, and deduplicated
  `Recommended` ordering, scope/category filter interactions, direct workflow
  round-trip, catalog cards (`44dp` tile, `8dp` gaps, `16dp` edge, attention
  label with warning `triangle-alert` glyph before ink text), hero buttons equal
  width stacking above `1.3×` font scale,
  accounts card with inset hairline dividers, optimistic policy coalescing and
  failure Snackbar routing, proactive reconnect, `Setup incomplete` /
  `Setup unavailable` / `Permission update required` statuses, collapsible
  `Setup instructions` keeping required fields visible and preserving drafts
  across toggles and external links, post-connect naming (in-place substep, six
  preset chips, exclusions, concurrent readbacks), and Firewall Permissions
  read-only vs. editable modes, `Ask every time` default, category batch menus,
  `Reset`, exit/discard state, Back while saving, and `320dp` / `200%` wrapping.
- On Android, close the panel during a pending account check. Verify that
  focus returns when the action becomes available and stays in Search if
  the user has moved there.
- With an Android keyboard, close an account panel and check that focus
  returns to its row once the detail window regains focus. Cancel a custom
  connector deletion and verify the same timing for the More button.
- On iOS: verify Settings → Connections → `Connectors` (`Connected` /
  `Discover`, `Needs attention` split, `36pt` short category chips, direct `+`
  connect vs. card detail), Composer `+` → `Connectors` sheet (built-in +
  connected custom services with `puzzle` fallback, read-only `Cloud Browser`
  workspace availability in new and existing chats, `Confirm settings` badge),
  pushed `Manage accounts` pagination/search and
  blocking policy writes, `Connection methods` card for multi-method services,
  direct browser OAuth launch when no inputs/notices exist, native provider app
  fallback for Strava/TikTok/Dropbox, and pushed Firewall Permissions
  (`Allow for` picker, `Set all permissions`, `Reset` alert, category subpages,
  `Unknown operations`, silent discard on close).

# Custom connectors

Shared connector catalog grouping, account panels, authorization flows, and
post-connect naming live in [Connectors](connectors.md).

Full user-managed custom HTTP API and MCP connector management (catalog
listing, `+ New` creation, editing, sharing, and deletion) is currently shipped
on **Android**. On **iOS**, existing connected custom connectors appear only in
the composer `+` → `Connectors` modal sheet (rendered with the `puzzle` fallback
icon when no custom logo is available) and in-chat authorization cards for
connecting, reconnecting, or managing member account access policies; there is
currently no custom-connector creation, editing, sharing, deletion, or Settings
catalog UI on iOS.

## Catalog and detail presentation

Currently implemented on Android. User-managed custom HTTP and MCP connectors
appear alongside built-in services in [Workspace search](workspace-search.md)
and the [Connectors catalog](connectors.md#catalog) (while integration-managed
custom connectors such as Feishu are excluded from catalog, search, and detail):

- **`Custom` scope filter:** Lists all user-managed custom connectors
  (connected and unconnected, showing connected status or protocol · target
  subtitle); confirmed empty shows `No custom connectors yet` with
  `Discover connectors` (resetting scope to `All`).
- **Marks & monograms:** Render the connector's validated PNG icon, or a
  deterministic monogram circle using the registered
  [monogram typography](../shared/foundations.md#registered-typography-exceptions)
  and [categorical color palette](../shared/foundations.md#color-exceptions).
- **Detail header:** In the shared
  [hero card](connectors.md#service-detail-and-accounts), show the protocol ·
  target summary and the workspace access label (`Only me`,
  `Workspace · Can view`, or `Workspace · Can edit`) in `OnSurfaceVariant`
  under the name. The overflow menu sits at the card's top end on wide layouts.
  Omit the `Permissions` firewall row on custom connectors.

### Platform differences (Catalog and detail presentation)

- **Android:** Full catalog presence (`All`, `Connected only`, and `Custom`
  scopes), monogram fallback circles, dedicated detail page with hero header,
  accounts, and owner/editor overflow actions.
- **iOS:** Connected custom connectors surface only inside the composer
  `Connectors` sheet (with `puzzle` fallback glyph) for per-chat account
  policies and management, and through in-chat authorization cards for
  connecting or reconnecting accounts. Custom connectors (connected or
  unconnected) are not listed in Settings → Connections → `Connectors`.

## Custom connector editor

Currently implemented on Android. Full-pane adaptive editor (`720dp` cap,
`TopAppBar`, scrollable form body + pinned bottom `Cancel` / `Create` or `Save`
action bar) opened from catalog `+ New` (full screen on phone, right detail pane
on wide two-pane) or detail `More → Edit`
([360ms slide-over](../shared/motion.md#page-transitions-and-predictive-back)
push/pop inside the detail host). Clean Back returns directly (with predictive Back); dirty edits confirm
discard on Back and hub navigation; saving locks exit.

- **Type & identity:** Choose `HTTP API` or `MCP · Streamable HTTP` on create
  (immutable on edit). Optional `56 × 56dp` icon picker (themed as the logo
  tile: `FieldFill`, `27%` corners; system photo picker images only, accepting
  PNG, JPEG, or WebP up to `2 MB` and `32 × 32` to `4096 × 4096 px`, normalized
  into a square icon and removable; saving leaves an unchanged icon intact and
  clears a removed icon) and `Display name` (`<= 128` chars). On Android,
  if the image is not from an external provider, show the unreadable-image
  error and keep the current icon.
- **Routing:** Multiline `Allowed URL prefixes` (one HTTPS prefix per line;
  server invalid-prefix validation errors surface inline under the field, focus
  the field automatically, and clear on edit) for HTTP API; single-line
  `MCP server URL` for MCP.
- **Authentication:** `No authentication`, `API authentication`, `Automatic`
  (MCP only, defaulted when switching to MCP on create), or `Custom OAuth app`.
  - _API authentication:_ Dynamic `Header` / `Query parameter` injection rows
    (`Authorization` / `Bearer {{secret}}` default; target swap with `api_key` /
    `{{secret}}`; case-insensitive header and case-sensitive query duplicate
    detection; removing `{{secret}}` from all rows surfaces an inline error).
    For advanced definitions such as multiple fields or custom keys, show a
    full-width read-only notice in place of the injection rows:
    `To keep advanced credential fields and injection rules, leave API authentication selected when you save.`
  - _Custom OAuth app:_ Authorization URL, Token URL, Client ID, Token endpoint
    authentication (`Client secret in request body`,
    `HTTP Basic authentication`, `None (public client)`), masked Client secret
    with visibility toggle (protected against screenshots while actively
    visible; cleared on close, save, auth-mode change, or switch to public
    client while surviving configuration changes; optional on edit to keep the
    saved secret when credentials and endpoints stay unchanged, otherwise
    displaying an inline re-entry prompt
    `Enter the client secret to save these OAuth changes.`),
    whitespace/newline Scopes, read-only workspace OAuth callback URL (on the
    `FieldFill` code surface, `8dp` corners) with clipboard copy feedback, and
    compact inline collapsible `OAuth options` (`16dp` rotating chevron; `PKCE`
    locked to `S256` for public clients; optional `Resource`, `Audience`,
    `Access type`, `Prompt` while preserving additional custom authorization
    parameters configured on the web).
- **Validation, save & concurrency:** Edited required or over-limit fields show
  inline supporting errors on blur (matching
  [Editing and saving](../shared/state-and-feedback.md#editing-and-saving)).
  Bordered status notices span the full available width. Injection rows, the
  open `OAuth options` group, and the Basic Auth helper are field groups:
  Material 3 `Card` with `CardFill`, `16dp` corners, `12dp` padding, and `12dp`
  between fields. The pinned `Cancel` / `Save` bar has no rule above it.
  Breaking edits to existing OAuth connectors confirm disconnecting existing
  workspace OAuth accounts before submitting. On Android, compare the server's
  update timestamp across directory, detail and save responses for each connector.
  A late response must not roll back a newer route or restore edit access.
  If definitions differ at the same timestamp, keep the draft read-only
  until a fresh detail read confirms the configuration. A directory refresh
  does not extend the lifetime of a cached detail.
  If a refresh changes the definition or revokes access, dismiss any open
  confirmation and cancel any update still waiting for credentials, including
  a rename. A connector
  missing from a successful refresh of the full directory is unavailable.
  Cancel any earlier detail read and clear the current and cached details.
  Keep the draft read-only until a new detail read restores access.
  Ask again if saving would still disconnect accounts. An identical refresh
  leaves the save in progress.
  Once the update has been sent, wait for its response even if a refresh
  already shows the new values. A successful response closes the editor.
  Keep the newest confirmed route and permissions for the next edit while
  the normal post-save refresh runs. If access was lost, a failed response
  keeps the draft read-only until access returns.
  Use muted text for access changes, unavailable configurations, and saves
  without a confirmed outcome. Use the error color for a rejected save.
  When the directory refreshes, use the updated route and access settings
  when reopening the editor from the current or a cached detail screen.
  If the detail request reports that the connector is unavailable, keep
  editing, sharing, and deletion disabled until detail access is restored.
  After saving, refresh the account overview and detail status. Failed creation shows
  `Couldn’t create this custom connector. Your draft is kept.`; failed edits show
  `Couldn’t save. Your changes are kept.`. Successful creation inserts the
  connector into the catalog and opens its detail screen (switching from
  `Connected only`, clearing any category filter, and clearing any active search
  keyword so the new connector remains reachable). Untouched open editors adopt
  newer confirmed readbacks without clobbering unchanged fields; dirty editors
  keep user edits with an updated baseline; if the connector becomes unavailable
  or edit permission is revoked, refresh catalog/access cleanly and disable
  saving.

## Sharing and deletion

Currently implemented on Android. When viewing a user-managed custom connector
that the signed-in member can edit (creators and workspace editors), expose a
`More` (`⋮`, `ellipsis-vertical`, `48 × 48dp`) overflow menu as the trailing
`TopAppBar` action on phone and trailing header action on wide two-pane layouts
(omitted for non-owner viewers):

- **Edit** (creators and workspace editors): Pushes the
  [Custom connector editor](#custom-connector-editor) inside the detail host
  and restores keyboard focus to `More` on save or close.
- **Share** (creator only): Opens a
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  titled `Share <name>` with concise helper copy and three radio choices:
  `Only me`, `Workspace · Can view`, and `Workspace · Can edit`. Moving from a
  shared workspace role to `Only me` displays a polite warning that other
  members will lose access and their workflows may stop working. Enable `Save`
  only when the selection differs from the confirmed access mode. If either
  changes before the tap is handled, keep the panel open and ignore that tap.
  Show inline full-width status errors on failure without discarding the selection
  (removing the connector if unavailable and refreshing stale ownership if
  sharing permission was revoked). Restore keyboard focus to `More` on save or
  dismiss.
- **Delete** (creator only): Opens the
  [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs)
  titled `Delete <name>?` explaining irreversible removal of access and
  workspace members’ saved secrets (`Error` destructive confirm button, pending
  `Deleting…` state, inline errors on failure). Confirmed deletion removes the
  custom connector from the directory, `All` search, and overview, closes detail
  on phone (or clears selection to the empty placeholder on wide two-pane), and
  restores focus to the nearest surviving directory row or empty fallback.

## Verification

- On Android: verify HTTP API and MCP Streamable HTTP creation/editing across
  all four authentication modes (header/query injection, `{{secret}}`
  validation, the advanced credential notice and preservation of fields and
  injection rules when saving with API authentication, screenshot-protected
  Client secret, optional secret retention vs. re-entry prompt, and breaking
  OAuth disconnect confirmation).
- On Android, refresh an OAuth definition during confirmation. Check identical
  data, a changed definition and a match with the draft. Change the route
  while a rename or confirmed OAuth edit waits for credentials. Verify that
  neither submits an update. Repeat after dispatch and verify that the editor waits
  for the response. Cancel Discard with
  `Keep editing` and verify the previous field, selection and keyboard.
- On Android, deliver an older directory after a newer detail and repeat in
  reverse. Check that renaming preserves the new OAuth route and that a
  viewer cannot edit. For different routes with the same timestamp, verify
  that the draft survives and saving waits for fresh detail and a new confirmation.
- On Android: verify catalog `+ New` reachability across empty/populated
  states, icon normalization and recovery after a rejected image,
  inline invalid-prefix auto-focus, on-blur validation, and dirty Back /
  wide-hub discard guards.
- On Android: verify owner vs. editor vs. viewer `More` gating, owner-only
  `Share` (revoke warning, error retry, focus return) and `Delete`
  (directory/search eviction, phone exit vs. wide clear), and `320dp` / `200%`
  wrapping in light and dark themes.
- On iOS: verify connected custom connectors appear in the composer
  `Connectors` sheet with the `puzzle` fallback glyph when unbranded, open
  account policy management cleanly, and support connect/reconnect flows from
  in-chat authorization cards without exposing unsupported creation or editing
  controls.

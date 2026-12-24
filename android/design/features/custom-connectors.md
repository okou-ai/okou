# Custom connectors

Shared connector catalog grouping, account panels, authorization flows, and
post-connect naming live in [Connectors](connectors.md).

## Catalog and detail presentation

User-managed custom HTTP and MCP connectors appear alongside built-in services
in [Workspace search](workspace-search.md) and the
[Connectors catalog](connectors.md#catalog) (while integration-managed custom
connectors such as Feishu are excluded from catalog, search, and detail):

- **`Custom` scope filter:** Lists all user-managed custom connectors
  (connected and unconnected, showing connected status or protocol · target
  subtitle); confirmed empty shows `No custom connectors yet` with
  `Discover connectors` (resetting scope to `All`).
- **Marks & monograms:** Render the connector's validated PNG icon, or a
  deterministic monogram circle using the registered
  [monogram typography](../../../mobile/design/shared/foundations.md#registered-typography-exceptions)
  and [categorical color palette](../../../mobile/design/shared/foundations.md#color-exceptions).
- **Detail header:** In the shared [hero
  card](connectors.md#service-detail-and-accounts), show the protocol · target
  summary and the workspace access label (`Only me`, `Workspace · Can view`, or
  `Workspace · Can edit`) in `OnSurfaceVariant` under the name. The overflow
  menu sits at the card's top end on wide layouts. Omit the `Permissions` firewall row on
  custom connectors.

## Custom connector editor

Full-pane adaptive editor (`720dp` cap, `TopAppBar`, scrollable form body +
pinned bottom `Cancel` / `Create` or `Save` action bar) opened from catalog
`+ New` (full screen on phone, right detail pane on wide two-pane) or detail
`More → Edit` (`250ms` push/pop inside the detail host). Clean Back returns
directly (with predictive Back); dirty edits confirm discard on Back and hub
navigation; saving locks exit.

- **Type & identity:** Choose `HTTP API` or `MCP · Streamable HTTP` on create
  (immutable on edit). Optional `56 × 56dp` icon picker (themed as the logo
  tile: `FieldFill`, 27 % corners; system photo picker images only, accepting
  PNG, JPEG, or WebP up to `2 MB` and `32 × 32` to `4096 × 4096 px`, normalized
  into a square icon and removable; saving leaves an unchanged icon intact and
  clears a removed icon) and `Display name` (`<= 128` chars).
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
    authentication (`Client secret in request body`, `HTTP Basic
    authentication`, `None (public client)`), masked Client secret with
    visibility toggle (protected against screenshots while actively visible;
    cleared on close, save, auth-mode change, or switch to public client while
    surviving configuration changes; optional on edit to keep the saved secret
    when credentials and endpoints stay unchanged, otherwise displaying an
    inline re-entry prompt `Enter the client secret to save these OAuth
    changes.`), whitespace/newline Scopes, read-only workspace OAuth callback
    URL (on the `FieldFill` code surface, `8dp` corners) with clipboard copy
    feedback, and compact inline collapsible `OAuth options` (`16dp` rotating
    chevron; `PKCE` locked to `S256` for public clients; optional `Resource`,
    `Audience`, `Access type`, `Prompt` while preserving additional custom
    authorization parameters configured on the web).
- **Validation, save & concurrency:** Edited required or over-limit fields show
  inline supporting errors on blur (matching [Editing and
  saving](../../../mobile/design/shared/state-and-feedback.md#editing-and-saving)). Bordered status
  notices span the full available width. Injection rows, the open `OAuth
  options` group and the Basic Auth helper are field groups: Material 3 `Card`
  with `CardFill`, `16dp` corners, `12dp` padding and `12dp` between fields. The
  pinned `Cancel`/`Save` bar has no rule above it. Breaking edits to existing
  OAuth connectors confirm disconnecting existing workspace OAuth accounts
  before submitting, and edits refresh account overview and detail status after
  save. Failed creation shows `Couldn’t create this custom connector. Your draft
  is kept.`; failed edits show `Couldn’t save. Your changes are kept.`.
  Successful creation inserts the connector into the catalog and opens its
  detail screen (switching from `Connected only`, clearing any category filter,
  and clearing any active search keyword so the new connector remains
  reachable). Untouched open editors adopt newer confirmed readbacks without
  clobbering unchanged fields; dirty editors keep user edits with an updated
  baseline; if the connector becomes unavailable or edit permission is revoked,
  refresh catalog/access cleanly and disable saving.

## Sharing and deletion

When viewing a user-managed custom connector that the signed-in member can edit
(creators and workspace editors), expose a `More` (`⋮`, `ellipsis-vertical`, `48 × 48dp`)
overflow menu as the trailing `TopAppBar` action on phone and trailing header
action on wide two-pane layouts (omitted for non-owner viewers):

- **Edit** (creators and workspace editors): Pushes the
  [Custom connector editor](#custom-connector-editor) inside the detail host
  and restores keyboard focus to `More` on save or close.
- **Share** (creator only): Opens a
  [shared adaptive panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs)
  titled `Share <name>` with concise helper copy and three radio choices:
  `Only me`, `Workspace · Can view`, and `Workspace · Can edit`. Moving from a
  shared workspace role to `Only me` displays a polite warning that other
  members will lose access and their workflows may stop working. Enable `Save`
  only when the selection differs from the confirmed access mode, show inline
  full-width status errors on failure without discarding the selection
  (removing the connector if unavailable and refreshing stale ownership if
  sharing permission was revoked), and restore keyboard focus to `More` on save
  or dismiss.
- **Delete** (creator only): Opens the [shared confirmation
  dialog](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs) titled
  `Delete <name>?` explaining irreversible removal of access and workspace
  members’ saved secrets (`Error` destructive confirm button, pending
  `Deleting…` state, inline errors on failure). Confirmed deletion removes the
  custom connector from the directory, `All` search, and overview, closes detail
  on phone (or clears selection to the empty placeholder on wide two-pane), and
  restores focus to the nearest surviving directory row or empty fallback.

## Verification

- Verify HTTP API and MCP Streamable HTTP creation/editing across all four
  authentication modes (header/query injection, `{{secret}}` validation,
  the advanced credential notice and preservation of fields and injection
  rules when saving with API authentication, screenshot-protected Client secret,
  optional secret retention vs. re-entry prompt, and breaking OAuth disconnect
  confirmation).
- Verify catalog `+ New` reachability across empty/populated states, icon
  normalization, inline invalid-prefix auto-focus, on-blur validation, and
  dirty Back / wide-hub discard guards.
- Verify owner vs. editor vs. viewer `More` gating, owner-only `Share` (revoke
  warning, error retry, focus return) and `Delete` (directory/search eviction,
  phone exit vs. wide clear), and `320dp` / `200%` wrapping in light and dark
  themes.

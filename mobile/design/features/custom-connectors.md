# Custom connectors

Use this chapter for user-managed HTTP API and MCP definitions.
[Connectors](connectors.md) covers account management, authorization,
post-connect naming and service discovery.

## Catalog and detail presentation

The [catalog](connectors.md#catalog) includes user-managed connectors alongside
built-ins. `Custom` shows both connected and unconnected entries. For
`No custom connectors yet` offer `Discover connectors` to reset to `All`. Show
connection status or protocol · target.

Use the uploaded mark or a stable circular initial with
[monogram typography](../shared/foundations.md#registered-typography-exceptions)
and the [categorical palette](../shared/foundations.md#color-exceptions). Under
the name on [detail](connectors.md#service-detail-and-accounts), show protocol
· target and the workspace role in muted text. Omit firewall controls.

On iOS use the [composer sheet](connectors.md#settings-and-composer) for
connected custom services (`puzzle` when unbranded) and conversation cards for
connection or repair. Keep definition management separate from these account
controls.

## Custom connector editor

Open from catalog `+ New` or detail `More` → `Edit`. Use a full page on phones
or the detail pane in wide windows. Keep the form scrollable above
[pinned actions](../shared/components.md#tool-directories-and-actions) for
`Cancel` and `Create` or `Save`. Confirm dirty navigation away and block exit
during submission.

### Identity and destination

- Choose `HTTP API` or `MCP · Streamable HTTP` at creation. The type stays
  fixed. Limit `Display name` to 128 characters.
- Use a removable `56` square icon tile with 27% corners on `FieldFill`. In the
  system photo picker accept PNG, JPEG or WebP up to 2 MB, from 32 × 32 through
  4096 × 4096 pixels. Show a square crop. Keep the existing icon with an
  unreadable-image error for invalid or inaccessible sources.
- For HTTP, enter one HTTPS prefix per line in `Allowed URL prefixes`. Focus
  invalid prefixes and show inline feedback until edited. For MCP, use a
  single-line `MCP server URL`.

### Authentication

Offer `No authentication`, `API authentication`, `Custom OAuth app` and, for
MCP, `Automatic`. Default to Automatic on switching to MCP during creation.
Explain discovery, registration, unavailable providers, unsafe destinations or
changed configuration in the panel. Allow another attempt for recoverable
failures.

Group credential rows and expanded options on `CardFill` with `16` corners,
`12` padding and `12` gaps.

**API authentication** lets members add or remove `Header` and
`Query parameter` rows. Default to `Authorization` with `Bearer {{secret}}` or
`api_key` with `{{secret}}` when changing target. Ignore case for duplicate
header names and respect case for query names. Require at least one
`{{secret}}` placeholder.

For advanced definitions, replace those rows with a full-width notice. Keep the
existing fields and behavior when saving with the same mode.

> To keep advanced credential fields and injection rules, leave API authentication selected when you save.

**Custom OAuth app** collects Authorization URL, Token URL, Client ID, token
endpoint authentication and space- or line-separated Scopes. Offer
`Client secret in request body`, `HTTP Basic authentication` and
`None (public client)`. Show the read-only workspace callback URL with explicit
copy and feedback.

- Mask the client secret. Protect the screen from capture while revealed.
  Preserve input through rotation and clear it on exit, save, authentication
  change or switching to a public client.
- An unchanged client and endpoints can retain the saved secret. When re-entry
  is necessary show `Enter the client secret to save these OAuth changes.`
- Expand `OAuth options` inline for `Resource`, `Audience`, `Access type` and
  `Prompt`. Lock `PKCE` to `S256` for public clients. Preserve additional
  options set on the web.

### Validation and saving

Follow [shared editing](../shared/state-and-feedback.md#editing-and-saving)
with inline validation on blur after edits. Use full-width status notices.
Confirm changes that would disconnect existing workspace accounts. If the
definition or edit access changes before submission, dismiss the approval and
require fresh confirmation for any remaining impact.

Keep the draft read-only when access or configuration is uncertain. Disable
editing, sharing and deletion while unavailable. Restore actions only with
confirmed permission. Reopen with the latest confirmed destination and access.
Show muted feedback for unavailable or uncertain outcomes and error text for
rejected changes.

- On failure show `Couldn’t create this custom connector. Your draft is kept.`
  or `Couldn’t save. Your changes are kept.`
- Close on confirmed success and update account status. After creation clear
  obstructing search and category filters, leave `Connected only` and open the
  new detail.

## Sharing and deletion

Show `More` at the end of the toolbar or wide header for creators and workspace
editors. Both can edit. Hide the menu for viewers. Use
[shared dialogs and panels](../shared/components.md#menus-panels-and-confirmation-dialogs)
and [focus return](../shared/components.md#press-hover-focus-and-selection).

Only the creator can share or delete.

- `Share <name>` offers `Only me`, `Workspace · Can view` and
  `Workspace · Can edit`. Warn before unsharing that others lose access and
  workflows may stop. Follow the
  [sharing edit rules](../shared/state-and-feedback.md#sharing-edits) when
  access changes. On failure keep the selection and show the error inline.
- Confirm `Delete <name>?` with a destructive action explaining irreversible
  loss of access and members’ saved secrets. Show `Deleting…` and keep failures
  inline. On success remove the entry from search, directory and overview.
  Return to the list or wide placeholder and focus the nearest remaining row or
  empty state.

## Verification

- Check discovery, empty results, marks and custom account actions in chat.
- Check type selection, image rejection, prefix errors and keyboard navigation.
- Verify all authentication choices, duplicate fields and preservation of
  advanced settings.
- Check secret masking, re-entry and disconnect confirmation on changed
  credentials.
- Check draft recovery, read-only states and permission changes during editing.
- Check role-specific actions and deletion in both pane sizes. Verify the
  selection and unsharing warning when access changes.

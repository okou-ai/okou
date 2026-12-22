# Computers

Full-window interactive remote desktop and terminal sessions live in
[Remote sessions](remote-sessions.md).

## Catalog

Host the Computers directory inside the `Computers` category of
[Workspace search](workspace-search.md) using the shared search bar (matching
device display names and connection names),
[segmented directory rows](../shared/components.md#tool-directories-and-actions),
and [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
Refresh an open directory once on foreground return, and invalidate immediately
after realtime remote-device updates, owned host-presence changes, resync, or
conversation approval card changes.

- Expose a scope filter (`All` / `My devices` / `Shared with me`) inside the
  trailing `filter_list`
  [secondary-filter menu](../shared/components.md#search-bars-and-filters),
  tinting the filter button when narrowed to `My devices` or `Shared with me`.
- **Default `All` (blank query):** Show [Okou Cloud Computers](#okou-cloud-computers)
  above `My devices` (with linked owned computers `used / limit` in the section
  heading when a workspace limit applies) and `Shared with me`. Hide Okou Cloud
  Computers when a search query is active or when scope is narrowed.
- **Owned host live presence:** While the directory or detail is visible and
  resumed, resolve live online/offline status for each owned computer’s desktop
  connections. Never probe owner host presence for computers shared with the
  current member. Isolate per-host presence failures so a row degrades cleanly
  to its last-seen timestamp without failing the directory.
- **Row presentation:** Use segmented directory rows (`40 × 40dp` leading tile
  with `computer` glyph for owned computers or `group` glyph for shared
  computers, `bodyLarge` name, supporting status/access summary, and trailing
  `chevron_right`). For owned computers, display a `7dp` status dot (`Primary`
  for `Online`, `OnSurfaceVariant` for `Offline`), and show a `Primary`
  `Update available` label when a newer software version exists (or `Updating…`
  while a remote update is in progress).
- **Empty states:** Show `No computers linked yet` when `All` or `My devices`
  has no linked computers (in `All` when Okou Cloud Computers is visible, keep
  Cloud Computers above the local empty message), `No shared computers` when
  `Shared with me` is empty (offering `Show all computers` to reset scope to
  `All`), and `No matching computers` with `Clear search` when a search returns
  no matches.

## Connect a computer

When the member can access the workspace directory and the query is blank in
`All` or `My devices`, offer a trailing `Connect`
[`TextButton`](../shared/components.md#tool-directories-and-actions) with `add`
beside the `My devices` heading (keeping this heading when only shared computers
exist in `All`). In the empty directory, offer `Connect a computer` below the
empty message instead. Keep either action visible but disabled until the
workspace is ready. Keep search and `Shared with me` focused on their results.

Open `Connect a computer` in the
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs).
Confirm the current list before showing installation steps. If the member has
reached the workspace computer limit, explain that they need to remove a
computer first (counting each owned computer with a connection once, separately
from cloud concurrency). Closing returns to the directory and restores keyboard
focus to the entry action.

- Use `Mac` and `Linux` primary tabs, starting on Mac and preserving tab
  selection during refresh and resize. Ask members to use the same account and
  workspace as on the phone; copy links or commands only on request.
- **Mac:** Provide the Okou Desktop download for Apple silicon and macOS 14 or
  later, plus System Settings → Privacy & Security instructions for enabling
  Screen Recording and Accessibility (repeating this guidance in the detail of
  an owned, offline Mac running Okou Desktop; offline status alone cannot
  identify a missing permission).
- **Linux:** Provide separate commands to install Okou Node, sign in via the
  printed link, and start the user service. Explain foreground usage without a
  systemd user service and that headless servers offer Terminal only.
- **Check connection:** Compare the current member’s connections against the
  baseline confirmed at panel entry (preserving the baseline across tabs,
  retries, foreground returns, and live updates). Keep the primary action in
  place while checking (`Check connection`, or `Try again` if the initial list
  read failed before instructions appeared). Show
  `No new computer found. Check your workspace and try again.` or
  `Couldn’t check the connection. Try again.` in `bodyMedium` `OnSurfaceVariant`
  above the actions, preserving instructions on failure.
- Show all newly linked computers above the steps, even if a registration
  filled the last slot, using the directory’s status and rows (reconnecting an
  existing computer or receiving a share does not count). Selecting a result
  closes setup and opens its detail without granting access. Leaving the
  catalog or losing access to the directory closes setup.

## Okou Cloud Computers

Display Okou Cloud Computers (`cloud` icon) as a segmented overview section at
the top of the unfiltered `Computers` tab when the search query is empty:

- **Header:** `Okou Cloud Computers` with supporting explanation
  `Each running chat uses one cloud computer from your workspace.` Workspace
  admins on finite-limit plans see a trailing `Manage limit` `TextButton` with
  `open_in_new` (hidden while failed or when workspace concurrency is
  unlimited) opening the workspace Computers web page via
  [Authenticated first-party in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  (falling back to Custom Tabs and showing `Couldn’t open a browser.` on launch
  failure).
- **Concurrency summary:** Top-aligned tabular-digit KPIs (`headlineSmall`
  `Medium` `OnSurface` numerals, or `titleMedium` `Medium` when stacked, paired
  with `8dp` legend dots matching the 3-segment bar for `Working for you`,
  `Other members`, and `Available now` on finite-limit plans), followed on
  finite-limit plans by an `8dp` rounded 3-segment activity bar (`Primary`,
  `Secondary`, `SurfaceVariant`), plus workspace isolation copy (`Each cloud
  computer runs in an isolated environment.`). On unlimited workspaces, omit
  `Available now`, the activity bar, and the busy callout. When all finite
  slots are busy (`Available now` is `0`), display a `SurfaceContainerHigh`
  callout with `schedule`: `All cloud computers are busy. New messages wait
  until a slot opens.`
- **My active chats:** List the current member’s locally synchronized running
  chats below the Cloud Computers card (staying visible even while cloud
  concurrency is loading or failed) with the count beside the heading. Each
  clickable segmented row reuses the `16dp` breathing hollow `Primary` running
  ring from [Inbox](inbox.md#chat-and-project-rows), chat title, and trailing
  `chevron_right`; tapping opens the conversation (Back restores `Computers`
  and row focus). When no chats are running and `Working for you` is `0`, show
  `No active chats right now.`. When `Working for you` differs from the visible
  count, show `Some active runs may belong to background tasks or archived
  chats.`
- **Independent degradation:** Load cloud concurrency independently from the
  remote devices directory, refreshing on tab entry, foreground return, resync,
  workspace run-queue changes, and chat-activity updates. If the concurrency
  read fails without a cached snapshot, show `Couldn’t load cloud computer
  status` inside the Cloud Computers card while keeping linked computers usable
  (no manual retry button).

A linked Android host uses the `smartphone` glyph in the directory and detail
header. It counts toward the owner's device limit. Show presence, last seen,
rename and delete. Keep desktop sessions, New chat, computer updates, sharing
and general computer access controls off the phone entry.

## Computer detail

Selecting a computer opens its detail screen (full screen on phone with
[250ms horizontal slide-over](../shared/motion.md#page-transitions-and-predictive-back);
right pane on wide two-pane layouts with `Select a computer` placeholder when
none is selected). Computers shared with the current member (`Shared with me`)
strictly hide Rename, Delete, Sharing, Software updates, and owner host probes.

| Region             | Specification                                                                                                                                                                                                    |
| ------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Identity header    | `48 × 48dp` (`12dp` corners, `24dp` `computer` or `group` glyph) beside `headlineSmall` computer name and `bodyMedium` status line (`7dp` dot + `Online` / `Offline` / last seen, or `Shared with you`).         |
| Quick actions      | Wrapping row below identity header for [Remote sessions](remote-sessions.md#entry-and-session-chrome), `System usage`, and `New chat`.                                                                           |
| Software & updates | Shown for owned computers reporting software version (`Desktop` or `Node` + `vX.Y.Z`). When a newer release exists, show `Update available` (`vCurrent → vLatest`) with `Update` action (or `Updating…` in flight). |
| Agent access       | Shown when service-level access is supported. Transparent `ListItem` labeled `Agent access` opening a `244dp` [anchored action menu](../shared/components.md#menus-panels-and-confirmation-dialogs).              |
| Sharing            | Shown for owned computers supporting team sharing. `ListItem` showing `Only me`, `Whole organization`, or `N members`, opening the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs). |
| Connections        | Read-only segmented list of linked connections with connection name and last-seen time.                                                                                                                          |
| Management actions | Owned computers only: `Rename` opening the shared adaptive panel and destructive `Delete computer` opening the [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs).     |

### New chat and system usage

Group `New chat` and `System usage` with the
[remote session buttons](remote-sessions.md#entry-and-session-chrome) below the
identity header as wrapping `OutlinedButton` controls with standard `>= 48dp`
touch targets:

- **New chat:** Opens the current workspace’s new chat with a removable
  [computer mention](composer.md#at-sign-mention-suggestions). Offer it for
  owned and shared devices with a linked connection, even when offline, while
  preserving any existing draft and destination and leaving sending and access
  decisions to the member.
- **System usage:** Opens the
  [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  for computers advertising resource monitoring (requiring an online connection
  for owned computers and verifying shared access on open). Show CPU usage,
  used/total memory, used/total home disk, and download/upload rates (`—` for
  missing data, tabular digits, stable wrapping label/value rows). Show
  progress until the first sample; on live-stream connection failure, explain
  the condition in `bodyMedium` `OnSurfaceVariant` and offer explicit
  `Try again` (per [interactive session reconnect rules](../shared/state-and-feedback.md#automatic-retries)).
  Read only while visible and resumed; stop on dismissal or access loss.

### Agent access policy

- Supporting text summarizes the effective control policy: `Ask each time`,
  `Allow always`, `Allowed · <duration> remaining` (updating live while
  resumed), `Access active` (partial subset allowed), or `Blocked`.
- Menu choices follow workspace-permitted durations: `Ask each time` (or `Stop
  access and ask each time` when access is active), permitted allow durations
  (`Allow for 1 hour`, `Allow for 24 hours`, `Allow for 7 days`,
  `Allow for 14 days`, `Allow for 30 days`, `Allow always`), a divider before
  destructive `Block access`, and—whenever TCP network forwarding is allowed—a
  divider before `Stop network access`.
- Granting access triggers workspace reverification when required; revoking
  access (`Ask`, `Block`, `Stop network access`) does not. Check-mark permanent
  states only (`Ask`, `Allow always`, `Blocked`), leaving timed choices
  unchecked.
- Surface workspace duration limit rejections (`Choose a shorter access
  duration.`, refreshing permitted durations immediately), pending revocation
  (`Still closing previous access. Try again shortly.`), and save failures
  (`Couldn’t save the access policy change.`) via one pane Snackbar.

### Software updates

- **Confirmed online with remote update support:** Tapping `Update` opens a
  shared confirmation dialog (`Update <name>?`, `vCurrent → vLatest`, warning
  that active sessions may interrupt briefly, `Cancel` / `Update`). Confirming
  locks the version badge to `Updating…` until the computer re-registers on the
  new version. Surface offline/stale rejections (`Computer is offline or already
  updated.`) and delivery failures (`Couldn’t confirm the update request.`) via
  Snackbar.
- **Offline, unconfirmed presence, or manual update only:** Tapping `Update`
  opens the same shared confirmation dialog with a non-question title
  (`Update <name>`) and a single `Close` action explaining that the computer
  must be online to update remotely, or providing manual update instructions for
  Okou Desktop or Okou Node.

### Sharing, rename, and delete

Keep the open `Sharing` or `Rename` panel, edits and selection when the window
resizes or the device rotates. An active save continues once. Close the panel
when leaving the computer or losing the permission needed to edit it.

- **Sharing panel:** Mixed form sheet with leading-control `RadioButton` rows
  for `Only me`, `Whole organization`, and `Specific members` (expanding a
  multi-select leading-control `Checkbox` list of other workspace members loaded
  on open with a `250ms`-delayed static skeleton, or showing `Couldn’t load
  members` on read failure). Enable `Save` only when the audience changed and is
  valid (`>= 1` member for `Specific members`). Trigger reverification only
  when expanding the audience, never when narrowing. Keep the sheet open on
  save failure and display the error (`Couldn’t save sharing changes. Your
  changes are kept.` or `Still closing previous access. Try again shortly.`)
  inline in the `Error` status row `8dp` above the actions; restore focus to
  `Sharing` on dismiss or save.
- **Rename panel:** Single-line outlined text field (`1..120` trimmed
  characters; `Enter a name.` / `Name is too long.`), enabling `Save` only when
  trimmed text differs from the confirmed name. Keep edits on save failure
  (`Couldn’t save. Your changes are kept.`) or concurrent typing; restore focus
  to `Rename` when closed.
- **Delete confirmation:** Destructive shared confirmation dialog explaining
  that linked agent access will be revoked (`Delete computer?`, `Delete` in
  `Error`). On confirmed deletion, remove the computer from the directory and
  return to the catalog (phone) or placeholder (wide). On failure or pending
  revocation (`Still closing previous access. Try again shortly.`), keep the
  dialog open and show the error inline in the dialog status slot; restore
  focus to `Delete computer` on cancel.

## Verification

- Verify `Computers` catalog entry, `All` / `My devices` / `Shared with me`
  scope filter, Okou Cloud Computers KPIs/bar/busy callout/`My active chats`,
  and independent partial failure without blocking linked devices.
- Verify `Connect a computer` (before and after workspace preparation,
  Mac/Linux tabs, quota limit, baseline comparison, concurrent registrations,
  `OnSurfaceVariant` check failure, loss of directory access) and `System usage`
  (`OnSurfaceVariant` failure + `Try again` + pause cleanup) and `New chat`.
- Verify rotation while editing a name or sharing audience, including a save
  that finishes after rotation and a failed save that leaves the edits intact.
- Verify owner host presence probing and isolated per-host degradation,
  remote/manual updates, `Agent access` dynamic durations/reverification,
  `Sharing` expansion-only reverification, `Rename`, `Delete`, strict
  `Shared with me` read-only gating, and `320dp` / `200%` / light & dark / RTL
  layouts.

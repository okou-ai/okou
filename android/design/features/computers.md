# Computers

Full-window interactive remote desktop and terminal sessions live in
[Remote sessions](remote-sessions.md).

## Catalog

Host the Computers directory inside the `Computers` category of [Workspace
search](workspace-search.md) using the shared search bar (matching device
display names and connection names), [segmented directory
rows](../../../mobile/design/shared/components.md#tool-directories-and-actions), and [ten-minute
catalog memory cache](../../../mobile/design/shared/state-and-feedback.md#catalog-memory-cache).
Refresh an open directory once on foreground return, and invalidate immediately
after realtime remote-device updates, owned host-presence changes, resync, or
conversation approval card changes.

- Expose a scope filter (`All` / `My computers` / `Shared with me`) inside the
  trailing `list-filter`
  [secondary-filter menu](../../../mobile/design/shared/components.md#search-bars-and-filters),
  tinting the filter button when narrowed to `My computers` or `Shared with me`.
- **Default `All` (blank query):** Show `My computers` (with linked owned
  computers `used / limit` in the section heading when a workspace limit
  applies), then `Shared with me`, then [Okou Cloud Computers](#okou-cloud-computers).
  While the computers load or fail, the skeleton or failure
  stands in their place above the cloud card. Hide Okou Cloud Computers when a
  search query is active or when scope is narrowed to `My computers` or
  `Shared with me`.
- **Owned host live presence:** While the directory or detail is visible and
  resumed, resolve live online/offline status for each owned computer’s desktop
  connections. Never probe owner host presence for computers shared with the
  current member. Isolate per-host presence failures so a row degrades cleanly
  to its last-seen timestamp without failing the directory.
- **Computer card:** One card per computer, `10dp` apart:
  `CardFill` at the `20dp` card radius with no line, `12dp` padding and spacing.
  Its first row opens the detail: the `56dp`-wide computer picture without a
  tile, the name in `titleMedium` on at most two lines, the status line
  (`bodySmall`, muted, after a `6dp` dot: `success` when online, muted
  otherwise, none for shared computers), `Update available` or `Updating…` when
  it applies, and the shared trailing chevron. The colored computer illustration
  shows a display for shared computers and unknown
  software, a Mac or (by name) a Mac laptop for the desktop client, and a server
  for the node client.
  - Under it stand the computer's [session
    buttons](remote-sessions.md#entry-and-session-chrome), which open the viewer
    over the list without opening the detail.
  - When the agent has access now, a last line with a `16dp` `shield-check`
    says so (`Always allowed`, or until when). Asking and blocking draw no line.
- **Empty states:** Show `Connect your first computer` with one supporting
  sentence when `All` or `My computers` has no linked computers (the cloud card
  stays below it in `All`), `No shared computers` when `Shared with me` is empty
  (offering `Show all computers` to reset scope to `All`), and `No matching
computers` with `Clear search` when a search returns no matches. Recovery
  actions are tonal buttons, as in every empty state; `Connect a computer` in
  the empty directory is the page's one commit and takes the filled primary
  button.

## Connect a computer

When the member can access the workspace directory and the query is blank in
`All` or `My computers`, offer a trailing `Connect`
[`TextButton`](../../../mobile/design/shared/components.md#tool-directories-and-actions) with
`plus` beside the `My computers` heading (keeping this heading when only shared
computers exist in `All`). In the empty directory, offer `Connect a computer`
below the empty message instead. Keep either action visible but disabled until
the workspace is ready. Keep search and `Shared with me` focused on their
results.

Open `Connect a computer` in the
[shared adaptive panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs).
Confirm the current list before showing installation steps. If the member has
reached the workspace computer limit, explain that they need to remove a
computer first (counting each owned computer with a connection once, separately
from cloud concurrency). Closing returns to the directory and restores keyboard
focus to the entry action.

- Choose `Mac` or `Linux` with full-width Material segmented buttons themed as
  the shared segment control: a `48dp`
  capsule on `segment-track`, the selected segment on `segment-selected`,
  borders in the track colour so no seams show, no check mark so both segments
  keep their width, and `bodyMedium` medium labels in `OnSurfaceVariant` until
  selected. Start on Mac. Keep the selection during refresh and resize. Ask
  members to use the same account and workspace as on the phone. Copy links or
  commands only on request.
- Show each command in the shared code-block surface: the neutral `FieldFill`
  ground, `8dp` corners, monospace text and a muted `16dp` copy glyph in a
  `48dp` target.
- **Mac:** Under the setup illustration (`208 × 144dp` at most), give the Okou
  Desktop download for Apple silicon and macOS 14 or later. In System Settings →
  Privacy & Security, explain how to enable Screen Recording and Accessibility
  for Okou and reopen it if prompted. Repeat this guidance in the detail of an
  owned, offline Mac running Okou Desktop. Offline status alone cannot identify
  a missing permission.
- **Linux:** Under the server picture (`100dp` tall), give separate commands to
  install Okou Node, sign in via the
  printed link and start the user service. Explain how to run in the foreground
  without a systemd user service and that headless servers offer Terminal only.
- **Check connection:** Compare the current member’s connections with those
  confirmed at panel entry. Keep that starting point across tabs, retries,
  foreground returns and live updates. Keep the action in place while checking.
  Its label is `Check connection`, or `Try again` when the first read failed
  before the steps appeared. Show
  `No new computer found. Check your workspace and try again.` or
  `Couldn’t check the connection. Try again.` above the actions as a quiet
  `OnSurfaceVariant` note (never red), preserving the instructions
  after a failed check.
- Show all newly linked computers above the steps, even if a new registration
  filled the last slot. Use the directory’s status and rows. A linked computer
  may still be offline. Reconnecting an existing computer or receiving a share
  does not count. Selecting a result closes setup and opens its detail without
  granting access. Leaving the catalog or losing access to the directory closes setup.

## Okou Cloud Computers

Display Okou Cloud Computers (`cloud` icon) as an overview card below the
computers of the unfiltered `Computers` tab when the search query is empty: a
Material filled card at the large (`20dp`) radius in `CardFill`, `16dp` padding:

- **Header:** `Okou Cloud Computers` with supporting explanation
  `Each running chat uses one cloud computer from your workspace.` Google Play
  installs show the same usage information without a management action. In the
  website APK and debug builds, workspace admins on finite-limit plans see a
  trailing `Manage limit` `TextButton` with
  `arrow-up-right` (hidden while failed or when workspace concurrency is
  unlimited) opening the workspace Computers web page via [Authenticated
  first-party in-app
  WebView](../../../mobile/design/shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  (falling back to Custom Tabs and showing `Couldn’t open a browser.` on launch
  failure).
- **Concurrency summary:** Top-aligned tabular-digit KPIs (`headlineSmall`
  `Medium` `OnSurface` numerals, or `titleMedium` `Medium` when stacked, paired
  with `8dp` legend dots matching the 3-segment bar for `Working for you`,
  `Other members`, and `Available now` when a finite limit applies), followed on
  finite-limit plans by a `6dp` capsule 3-segment activity bar
  using `running` sky (working for you), `quietMark` grey (other members)
  and the neutral `fillSelected` track (available capacity; its legend dot adds
  an `OutlineVariant` hairline), plus workspace isolation copy (`Each cloud
computer runs in an isolated environment.`). On unlimited workspaces, omit
  `Available now`, the activity bar, and the busy callout. When all finite slots
  are busy (`Available now` is `0`), display a status banner:
  a `TonalFill` card at the `16dp` chat radius, a muted `16dp`
  `clock` glyph and one `bodySmall` muted sentence, never a coloured fill: `All
cloud computers are busy. New messages wait until a slot opens.`
- **Manage limit** is an ink (`OnSurface`) text action, never amber.
- **My active chats:** List the current member’s locally synchronized running
  chats below the Cloud Computers card (staying visible even while cloud
  concurrency is loading or failed) with the count beside the heading. Each
  clickable segmented row reuses the `16dp` breathing hollow `Primary` running
  ring from [Inbox](inbox.md#chat-and-project-rows), chat title, and trailing
  `chevron-right`; tapping opens the conversation (Back restores `Computers`
  and row focus). When no chats are running and `Working for you` is `0`, show
  `No active chats right now.`. Show cloud usage and the count of visible
  chats independently, even when they differ.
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
[250ms horizontal slide-over](../../../mobile/design/shared/motion.md#page-transitions-and-predictive-back);
right pane on wide two-pane layouts with `Select a computer` placeholder when
none is selected). Computers shared with the current member (`Shared with me`)
strictly hide Rename, Delete, Sharing changes, Software updates, and owner host probes.
White inset grouped cards stand on the `GroupedBackground`
ground, which the app bar shares; the bar is titled `Computer details` and holds
the `Manage computer` overflow menu, on wide panes too (without Back).

- **Identity card:** the `112dp`-wide computer picture over the computer name in
  Title 3 (`20sp` SemiBold), the status line, and the session buttons.
- **Help card:** only when no session can open: why (the client needs an update,
  the computer is not connected, or it offers no session), the Mac permission
  guidance for an owned, offline Mac, and `Check connection`, which reads the
  directory and the computer's hosts again.
- **Update card:** for owned computers with a newer release: `Update available`
  (`current → latest`) with a tonal `Update`, or the `running` spinner and
  `Updating…` in flight.
- **Agent access:** a `shield-check` row `Computer access` with the current
  policy and a chevron, `Stop network access` below it while network forwarding
  is allowed, and a footnote. See [Agent access policy](#agent-access-policy).
- **Connection details:** `System`, `Client` (product and version), `Sharing`
  (opening the sharing panel where the member may change it), and `Last seen`
  while an owned computer is not online. Connections are not listed one by one.
- **Manage computer menu:** `New chat` and `System usage`, a separator, then
  `Rename computer` and the destructive `Delete computer` for owned computers.

### New chat and system usage

Use the workspace Computers switch for both actions. They stand first in the
`Manage computer` menu. The menu's button shows a spinner while a chat opens.
A chat that could not open says so inside the identity card.

- **New chat:** Opens the current workspace’s new chat with a removable
  [computer mention](composer.md#at-sign-mention-suggestions). Offer it for
  owned and shared devices with a linked connection, even when offline, while
  preserving any existing draft and destination and leaving sending and access
  decisions to the member. [Chrome profiles](composer.md#at-sign-mention-suggestions)
  are optional. Choosing profiles in the composer uses existing Computer Control
  on a supported Mac. Opening a computer or starting a chat never requests
  Chrome profiles or changes access.
- **System usage** opens the [shared adaptive
  panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs) for
  computers advertising resource monitoring. Require an online connection for
  owned computers and check shared access when opening. Show CPU usage, used and
  total memory, used and total home disk and download and upload rates. Use a
  dash for missing data and stable, wrapping label and value rows. The rows
  stand in one grouped card. Until the first sample show a quiet loading row (a
  small muted spinner and `Connecting…`); on failure show
  one muted sentence (never red) and offer retry. Read only while the panel is
  visible and resumed. Stop on dismissal or access loss.

### Agent access policy

- The row's value names the effective control policy: `Ask every time`, `Always
allow`, until when a timed grant lasts, `Partial access` (some services
  allowed), or `Blocked`.
- The row opens the [shared adaptive
  panel](../../../mobile/design/shared/components.md#menus-panels-and-confirmation-dialogs) with
  grouped rows: `Ask every time` (or stopping the
  current access and asking again), the workspace-permitted durations, each with
  a chevron, and `Block access`. Asking and blocking apply at once.
- A duration first turns the panel to `Allow agent access?`: the computer, the
  duration, and what the agent will be able to do. Only `Confirm access` grants
  it; `Choose a different duration` and Back return to the choices.
- Granting access triggers workspace reverification when required; revoking
  access (`Ask`, `Block`, `Stop network access`) does not.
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

- **Sharing panel:** Mixed form sheet with one grouped card of check rows for
  `Only me`, `Workspace`, and `Selected members` (expanding a
  multi-select leading-control `Checkbox` list of other workspace members loaded
  on open with a `250ms`-delayed static skeleton, or showing `Couldn’t load
members` on read failure). Enable `Save` only when the audience changed and is
  valid (at least one member selected for `Selected members`). Trigger
  reverification only when expanding the audience (`Only me` → members/org,
  members → org, or adding new members), never when narrowing. Keep the sheet
  and its edits on save failure and display the error (`Couldn’t save sharing changes.
Your changes are kept.` or `Still closing previous access. Try again
shortly.`) inline in the `Error` status row `8dp` above the actions; restore
  focus to the `Sharing` row on dismiss or save.
- **Rename dialog:** A Material dialog with a single-line
  outlined text field (`1..120` trimmed characters) using shared rename form
  validation (`Enter a name.` / `Name is too long.`), enabling `Save` only when
  trimmed text differs from the confirmed name. Keep the dialog open on save
  failure with inline supporting text (`Couldn’t save. Your changes are kept.`),
  keep it open with edits intact if the user typed a newer name while a save
  succeeded, and restore focus to the `Manage computer` button when dismissed or
  saved.
- **Delete confirmation:** Destructive shared confirmation dialog explaining
  that linked agent access will be revoked (`Delete <name>?`, `Delete` in
  `Error`). On confirmed deletion, remove the computer from the directory and
  return to the catalog (phone) or placeholder (wide). On failure or pending
  revocation (`Still closing previous access. Try again shortly.`), keep the
  dialog open and show the error inline in the dialog status slot; restore focus
  to the `Manage computer` button on cancel.

## Verification

- Verify `Computers` catalog entry, `All` / `My computers` / `Shared with me`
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
- Verify visual presentation in light and dark: no amber outside a primary
  commit, the green online dot, the centred identity card, and stacked session
  buttons at large font sizes.

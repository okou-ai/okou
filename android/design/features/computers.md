# Computers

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
  above `My devices` (with linked owned computers `used / limit` in the
  section heading when a workspace limit applies) and `Shared with me`. Hide
  Okou Cloud Computers when a search query is active or when scope is narrowed
  to `My devices` or `Shared with me`.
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

When the member can access the workspace directory and the query is blank
in `All` or `My devices`, offer a trailing `Connect`
[`TextButton`](../shared/components.md#tool-directories-and-actions) with
`add` beside the `My devices` heading. Keep this heading when only shared
computers exist in `All`. In the empty directory, offer `Connect a computer`
below the existing empty message instead. Keep either action visible but
disabled until the workspace is ready. Keep search and `Shared with me`
focused on their results.

Open `Connect a computer` in the
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs).
Confirm the current list before showing installation steps. If the member has
reached the workspace computer limit, explain that they need to remove a
computer first. Count each owned computer with a connection once, separately
from cloud concurrency. Closing the panel returns to the same directory and
restores focus to the entry action.

- Use `Mac` and `Linux` primary tabs, starting on Mac. Keep the selection
  during refresh and resize. Ask members to use the same account and workspace
  as on the phone. Copy links or commands only on request.
- **Mac:** Give the Okou Desktop download for Apple silicon and macOS 14 or
  later. In System Settings → Privacy & Security, explain how to enable Screen
  Recording and Accessibility for Okou and reopen it if prompted. Repeat this
  guidance in the detail of an owned, offline Mac running Okou Desktop.
  Offline status alone cannot identify a missing permission.
- **Linux:** Give separate commands to install Okou Node, sign in via the
  printed link and start the user service. Explain how to run in the foreground
  without a systemd user service and that headless servers offer Terminal only.
- **Check connection:** Compare the current member’s connections with those
  confirmed at panel entry. Keep that starting point across tabs, retries,
  foreground returns and live updates. Keep the action in place while checking.
  Show `No new computer found. Check your workspace and try again.` or
  `Couldn’t check the connection. Try again.` above the actions, preserving
  the instructions after a failed check.
- Show all newly linked computers above the steps, even if a new registration
  filled the last slot. Use the directory’s status and rows. A linked computer
  may still be offline. Reconnecting an existing computer or receiving a share
  does not count. Selecting a result closes setup and opens its detail without
  granting access. Leaving the catalog or losing access to the directory
  closes setup.

## Okou Cloud Computers

Display Okou Cloud Computers as a segmented overview section at the top of the
unfiltered `Computers` tab when the search query is empty:

- **Header:** `Okou Cloud Computers` with supporting explanation
  `Each running chat uses one cloud computer from your workspace.` Workspace
  admins on finite-limit plans see a trailing `Manage limit` `TextButton` with
  an `open_in_new` icon (hidden while failed or when workspace concurrency is
  unlimited) that opens the workspace Computers web page via
  [Authenticated first-party in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  (falling back to Custom Tabs and showing `Couldn’t open a browser.` on launch
  failure).
- **Concurrency summary:** Top-aligned tabular-digit KPIs (`headlineSmall`
  `Medium` `OnSurface` numerals, or `titleMedium` `Medium` when stacked, paired
  with `8dp` legend dots matching the 3-segment bar for `Working for you`,
  `Other members`, and `Available now` when a finite limit applies), followed on
  finite-limit plans by an `8dp` rounded 3-segment activity bar using `Primary`
  (working for you), `Secondary` (other members), and `SurfaceVariant`
  (available capacity), plus workspace isolation copy (`Each cloud computer runs
  in an isolated environment.`). On unlimited workspaces (`limit = 0`,
  `available < 0`), omit `Available now`, the activity bar, and the busy
  callout. When a finite limit is full (`Available now` is `0`), display a
  `SurfaceContainerHigh` callout with `schedule` icon: `All cloud computers are
  busy. New messages wait until a slot opens.`
- **My active chats:** List the current member’s locally synchronized running
  chats as a top-level section directly below the Cloud Computers card (staying
  visible even while cloud concurrency is loading or failed) with the count
  beside the heading. Each clickable segmented row reuses the `16dp` breathing
  hollow `Primary` running ring from [Inbox](inbox.md#chat-and-project-rows),
  chat title, and trailing `chevron_right`; tapping opens the conversation (with
  Back restoring `Computers` and returning focus to that row). When no chats are
  running and `Working for you` is `0`, show `No active chats right now.`. When
  `Working for you` differs from the visible active chat count, show `Some
  active runs may belong to background tasks or archived chats.`
- **Independent degradation:** Load cloud concurrency independently from the
  remote devices directory, refreshing on tab entry, foreground return, resync,
  workspace run-queue changes, and chat-activity updates. If the concurrency
  read fails without a cached snapshot, show `Couldn’t load cloud computer
  status` inside the Cloud Computers card while keeping linked computers fully
  usable (no manual retry button).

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
| Software & updates | Shown for owned computers reporting software version (`Desktop` or `Node` + `vX.Y.Z`). When a newer release exists, show `Update available` (`vCurrent → vLatest`) with `Update` action (or `Updating…` in flight). |
| Agent access       | Shown when service-level access is supported. Transparent `ListItem` labeled `Agent access` opening a `244dp` [anchored action menu](../shared/components.md#menus-panels-and-confirmation-dialogs).              |
| Sharing            | Shown for owned computers supporting team sharing. `ListItem` showing `Only me`, `Whole organization`, or `N members`, opening the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs). |
| Connections        | Read-only segmented list of linked connections with connection name and last-seen time.                                                                                                                          |
| Management actions | Owned computers only: `Rename` opening the shared adaptive panel and destructive `Delete computer` opening the [shared confirmation dialog](../shared/components.md#menus-panels-and-confirmation-dialogs).     |

### New chat and system usage

Group both actions with the session actions below the identity header. Use
wrapping, outlined buttons and the same minimum touch targets as the session
actions.

- **New chat** opens the current workspace’s new chat with a removable
  [computer mention](composer.md#at-sign-mention-suggestions). Offer it for
  owned and shared devices with a linked connection, even when offline.
  Keep the current draft and destination. Leave sending and any access
  decision to the member.
- **System usage** opens the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  for computers advertising resource monitoring. Require an online connection
  for owned computers and check shared access when opening. Show CPU usage,
  used and total memory, used and total home disk and download and upload
  rates. Use a dash for missing data and stable, wrapping label and value rows.
  Show progress until the first sample and offer retry on failure. Read only
  while the panel is visible and resumed. Stop on dismissal or access loss.

### Personal remote sessions

Under the identity header, place a filled `Remote desktop` button
(`desktop_windows`) and an outlined `Remote terminal` button (`terminal`).
Use a filled button when only one mode is available. Wrap actions when needed.
Show only modes advertised by a connection on a computer supporting
interactive service sessions. Enable each owned mode only for a matching
online connection.
For a shared computer, confirm reachability and membership on open. Personal
access leaves Agent access unchanged.

Open one full-window viewer over the current detail, including on tablets.
Verify the current workspace when required and authorize only the selected
operation. Show `Connecting…` until the host responds. Use the shared small
app bar with Back, mode title, computer name and status, and a More menu for
the other available mode. Switching releases the previous connection. Keep
the screen private in system previews.

- **Remote desktop.** Keep `Connecting…` visible while the host waits for
  screen sharing permission (up to 90 seconds). Back cancels the attempt.
  Fit the display without changing its aspect ratio.
  Pinch to zoom, pan the enlarged image and use `Fit to screen` to reset.
  In portrait, offer a separate touchpad for relative movement, tap for
  left-click, long press for right-click and two-finger scrolling. Keep
  tracking a drag when it reverses direction and retain fractional movement
  during slow scrolling. Two-finger gestures on the display or touchpad never
  click, even if both fingers lift before zooming or scrolling starts. A
  single tap on the display targets that pixel. Expose the display to accessibility
  services as `Remote desktop`. In short windows prioritize the display.
  Keep the zoomed display in bounds as the window or keyboard changes size.
  Offer keyboard input and fullscreen. Send committed text before subsequent
  keys such as Enter, without forwarding IME composition. Start in control. `View only` stops
  remote input while preserving local zoom. `Take control` enables input.
- **Desktop tools.** Keep the same More menu for desktop-only computers.
  Open each tool in a private shared adaptive panel above the viewer. Back
  returns to the same desktop.
  - **Displays** lets owners and sharing recipients switch between authorized
    displays on the same stream, including in view-only mode. Show this tool
    when more than one is available. In fullscreen, open the same panel from
    a display icon beside Exit fullscreen. Use single-choice rows with the
    display number, primary marker and logical size. Check the latest choice
    while switching. Ignore repeated taps on that choice and allow the member
    to change it before the host replies. Keep the progress indicator until
    the new picture arrives.
    Refresh choices as displays change. Keep the current view when only
    another display changes. If the active display is the only one left,
    close the picker. Reconnecting a display does not reopen it.
    If the active display disappears, cover the old picture, stop input
    and let the member pick even one remaining display.
    Show `Waiting for a display…` when none remain. Fit each new capture,
    discard old gestures and preserve control or view-only mode. Resume
    input only after the first new picture.
  - **Resolution** uses single-choice rows for Auto, 1080p (default), 1440p
    and 4K where decoding is supported. Changing the capture ceiling starts
    a new stream and retains view-only mode. Keep the host display unchanged.
  - **Connection statistics** shows actual image size and codec, rendered
    frames per second, desktop upload and download rates, selected path and
    round-trip time. Sample once per second while the panel is visible.
    Exclude clipboard transfers.
  - **Clipboard** is available during control once the host confirms support
    for the current desktop. Hide it for unsupported sessions. Keep the
    actions disabled while locked and resume on unlock. Read the phone
    clipboard only on explicit send. Support one plain text item,
    PNG or file within the host limits. Skip sensitive items. Confirm the
    host write before reporting success, even when the computer clipboard
    changes during the upload. Never type or paste automatically.
    For a new computer copy, show its type or file name before the member
    chooses to copy to the phone. Fetch file bytes only on request. Use the
    system copy feedback when available. Keep transfer actions in place
    when an offer changes. Dismissing a pending transfer cancels only the
    clipboard helper. Offer retry when the helper stops responding. Discard
    earlier offers on change, lock, view-only, interruption or reconnect.
- **Remote terminal.** Create when no shell exists on first entry, attach
  the only shell or present the shared adaptive `Terminal sessions` panel
  for multiple choices. On refresh, keep the relative order of surviving
  shells, update their titles and append new shells. Use the same name or
  numbered fallback in the picker and the end confirmation. Prefer the last
  shell confirmed by the host on reconnect. Expose
  switch, `New terminal` and `End terminal` here. Use the shared confirmation
  dialog before ending a specific terminal and explain that running commands
  stop for everyone. Back only closes the viewer. Show `View only` until the
  host confirms control. Offer `Take control`, native IME, hardware keys and
  a scrollable shortcut strip. Only the controller sends input or size changes.
  Shortcuts honor the shell's cursor key mode and consume Ctrl just like
  physical keys.
  If the previous shell exits during a switch or creation, wait for the
  host's reply before offering another choice or enabling input.
  Send accepted keystrokes in order before a shell switch. Discard queued
  input if control is revoked. Keep the host grid aligned with the latest
  local size even when the keyboard opens and closes before the host replies.
- **Recovery.** Disconnect the active session on pause, even if the app
  resumes before the next frame. Clear live output on interruption. Offer
  explicit `Reconnect` on interruption, with fresh access checks. Never replay
  input. Explain denial, offline or unsupported hosts at the viewer. A
  missing or no longer shared connection shows the same access message as
  a denied session, without disclosing whether the computer exists. Retire
  the viewer on loss of workspace access, device removal or leaving detail.
  System Back dismisses the keyboard, panel or fullscreen mode before closing
  the viewer and restoring detail. The app bar Back button also dismisses a
  visible keyboard first, keeping the session connected. An interruption ends
  fullscreen mode. With the keyboard hidden, a single Back from the recovery
  screen returns to computer detail.

### Agent access policy

- Supporting text summarizes the effective control policy: `Ask each time`,
  `Allow always`, `Allowed · <duration> remaining` (updating live while
  resumed), `Access active` (partial subset allowed), or `Blocked`.
- Menu choices follow workspace-permitted durations: `Ask each time` (or `Stop
  access and ask each time` when access is currently active), permitted allow
  durations (`Allow for 1 hour`, `Allow for 24 hours`, `Allow for 7 days`,
  `Allow for 14 days`, `Allow for 30 days`, `Allow always`), a divider before
  destructive `Block access`, and—whenever TCP network forwarding is currently
  allowed—a divider before `Stop network access`.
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

- **Sharing panel:** Mixed form sheet with leading-control `RadioButton` rows
  for `Only me`, `Whole organization`, and `Specific members` (expanding a
  multi-select leading-control `Checkbox` list of other workspace members loaded
  on open with a `250ms`-delayed static skeleton, or showing `Couldn’t load
  members` on read failure). Enable `Save` only when the audience changed and is
  valid (at least one member selected for `Specific members`). Trigger
  reverification only when expanding the audience (`Only me` → members/org,
  members → org, or adding new members), never when narrowing. Keep the sheet
  open on save failure and display the error (`Couldn’t save sharing changes.
  Your changes are kept.` or `Still closing previous access. Try again
  shortly.`) inline in the `Error` status row `8dp` above the actions; restore
  focus to the `Sharing` row on dismiss or save.
- **Rename panel:** Single-line outlined text field (`1..120` trimmed
  characters) using shared rename form validation (`Enter a name.` / `Name is
  too long.`), enabling `Save` only when trimmed text differs from the confirmed
  name. Keep the sheet open on save failure with inline supporting text
  (`Couldn’t save. Your changes are kept.`), keep the sheet open with edits
  intact if the user typed a newer name while a save succeeded, and restore
  focus to `Rename` when dismissed or saved.
- **Delete confirmation:** Destructive shared confirmation dialog explaining
  that linked agent access will be revoked (`Delete computer?`, `Delete` in
  `Error`). On confirmed deletion, remove the computer from the directory and
  return to the catalog (phone) or placeholder (wide). On failure or pending
  revocation (`Still closing previous access. Try again shortly.`), keep the
  confirmation dialog open and show the error inline in `actionStatus`; restore
  focus to `Delete computer` on cancel.

## Verification

- Check setup before and after workspace preparation, first and additional
  computers, shared-only and filtered lists, both systems, offline Mac
  permission help, quota, retry, concurrent registrations, loss of directory
  access and return to the original directory.
- Exercise new chat with a draft, offline and shared computers, resource
  updates and missing disk data, capture changes in view-only, performance
  samples, clipboard privacy, upload failures and superseded file offers.
- Check single-display and multi-display sessions for both owners and shared
  members. Exercise fullscreen selection, rapid switching, view-only mode and
  removing and reconnecting displays while the panel is open.
- Check per-connection mode availability, owner vs. shared access, verification,
  Back, mode switching, revocation and reconnect without stale frames or input.
- Exercise desktop pointer positions at zoom, keyboard, touchpad and view-only
  controls, and terminal creation, attach, takeover, switching and confirmed
  termination. Check both viewers with the IME, landscape, split screen and
  large fonts.

- Verify `Computers` catalog entry, blank `All` 2×2 card (and `< 19em` / title
  overflow fallback to 4 segmented rows), `All` search `Top match` and
  `Computers` group, and `All` / `My devices` / `Shared with me` scope filter.
- Verify Okou Cloud Computers KPIs, 3-segment bar, busy callout when
  `Available now` is `0`, clickable `My active chats` rows with breathing
  running pulse, admin-only `Manage limit` web handoff, and independent partial
  failure without blocking remote devices.
- Verify owner host presence probing, isolated `503` fallback to last-seen
  timestamp, remote update states (online confirm, offline notice, manual
  instructions), `Agent access` dynamic durations / reverification / `Stop
  network access`, `Sharing` expansion-only reverification, `Rename` (`1..120`
  chars), `Delete`, strict `Shared with me` read-only gating, and `200%` font
  scale / light & dark / RTL / reduced-motion behavior.

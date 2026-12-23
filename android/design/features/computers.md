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

- Expose a scope filter (`All` / `My computers` / `Shared with me`) inside the
  trailing `filter_list`
  [secondary-filter menu](../shared/components.md#search-bars-and-filters),
  tinting the filter button when narrowed to `My computers` or `Shared with me`.
- **Default `All` (blank query):** Show `My computers` (with linked owned
  computers `used / limit` in the section heading when a workspace limit
  applies), then `Shared with me`, then [Okou Cloud Computers](#okou-cloud-computers),
  as iOS orders them. While the computers load or fail, the skeleton or failure
  stands in their place above the cloud card. Hide Okou Cloud Computers when a
  search query is active or when scope is narrowed to `My computers` or
  `Shared with me`.
- **Owned host live presence:** While the directory or detail is visible and
  resumed, resolve live online/offline status for each owned computer’s desktop
  connections. Never probe owner host presence for computers shared with the
  current member. Isolate per-host presence failures so a row degrades cleanly
  to its last-seen timestamp without failing the directory.
- **Computer card:** One card per computer, as iOS draws it, `10dp` apart: the
  page's `surface` at the `20dp` card radius with an `OutlineVariant` hairline
  (the search page is white, so the card needs an edge), `12dp` padding and
  spacing. Its first row opens the detail: the `56dp`-wide computer picture
  without a tile, the name in `titleMedium` on at most two lines, the status
  line (`bodySmall`, muted, after a `6dp` dot: `success` when online, muted
  otherwise, none for shared computers), `Update available` or `Updating…`
  when it applies, and the shared trailing chevron. The picture is iOS
  `ComputerImage`, in color: a display for shared computers and unknown
  software, a Mac or (by name) a Mac laptop for the desktop client, a server
  for the node client.
  - Under it stand the computer's [session buttons](#personal-remote-sessions),
    which open the viewer over the list without opening the detail.
  - When the agent has access now, a last line with a `16dp` `shield-check`
    says so (`Always allowed`, or until when). Asking and blocking draw no line.
- **Empty states:** Show `Connect your first computer` with one supporting
  sentence when `All` or `My computers` has no linked computers (the cloud card
  stays below it in `All`), `No shared computers` when `Shared with me` is empty
  (offering `Show all computers` to reset scope to `All`), and `No matching
computers` with `Clear search` when a search returns no matches. Recovery
  actions are outlined buttons, as iOS `OkouEmptyState` draws them; `Connect a
computer` in the empty directory is the page's one commit and takes the filled
  primary button, as on iOS.

## Connect a computer

Use the same workspace Computers switch as
[personal remote sessions](#personal-remote-sessions) for setup and Mac
permission help. Hide both and close setup when the switch turns off.

With a blank query in `All` or `My computers`, offer a trailing `Connect`
[`TextButton`](../shared/components.md#tool-directories-and-actions) with
`add` beside the `My computers` heading. Keep this heading when only shared
computers exist in `All`. In the empty directory, offer `Connect a computer`
below the existing empty message instead. Keep search and `Shared with me`
focused on their results.

Open `Connect a computer` in the
[shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs).
Confirm the current list before showing installation steps. If the member has
reached the workspace computer limit, explain that they need to remove a
computer first. Count each owned computer with a connection once, separately
from cloud concurrency. Closing the panel returns to the same directory and
restores focus to the entry action.

- Choose `Mac` or `Linux` with full-width Material segmented buttons (the iOS
  segmented picker's counterpart), themed as the Okou segment control: a `48dp`
  capsule on `segment-track`, the selected segment on `segment-selected`,
  borders in the track colour so no seams show, no check mark so both segments
  keep their width, and `bodyMedium` medium labels in `OnSurfaceVariant` until
  selected. Start on Mac. Keep the selection during refresh and resize. Ask members to use the same
  account and workspace as on the phone. Copy links or commands only on request.
- Show each command as the iOS code block: the neutral `fillHover` ground, an
  `OutlineVariant` hairline, `8dp` corners, monospace text and a muted `16dp`
  copy glyph in a `48dp` target.
- **Mac:** Under the setup illustration (`208 × 144dp` at most), give the Okou
  Desktop download for Apple silicon and macOS 14 or later. In System Settings → Privacy & Security, explain how to enable Screen
  Recording and Accessibility for Okou and reopen it if prompted. Repeat this
  guidance in the detail of an owned, offline Mac running Okou Desktop.
  Offline status alone cannot identify a missing permission.
- **Linux:** Under the server picture (`100dp` tall), give separate commands to
  install Okou Node, sign in via the
  printed link and start the user service. Explain how to run in the foreground
  without a systemd user service and that headless servers offer Terminal only.
- **Check connection:** Compare the current member’s connections with those
  confirmed at panel entry. Keep that starting point across tabs, retries,
  foreground returns and live updates. Keep the action in place while checking.
  Show `No new computer found. Check your workspace and try again.` or
  `Couldn’t check the connection. Try again.` above the actions as a quiet
  `OnSurfaceVariant` note (never red, as on iOS), preserving the instructions
  after a failed check.
- Show all newly linked computers above the steps, even if a new registration
  filled the last slot. Use the directory’s status and rows. A linked computer
  may still be offline. Reconnecting an existing computer or receiving a share
  does not count. Selecting a result closes setup and opens its detail without
  granting access. Leaving Computers ends the check.

## Okou Cloud Computers

Display Okou Cloud Computers as an overview card below the computers of the
unfiltered `Computers` tab when the search query is empty: a Material outlined card at
the large (`20dp`) radius in the page colour with an `OutlineVariant` hairline,
`16dp` padding:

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
  finite-limit plans by a `6dp` capsule 3-segment activity bar (the iOS meter's
  shape) using `running` sky (working for you), `quietMark` grey (other
  members) and the neutral `fillSelected` track (available capacity; its legend
  dot adds an `OutlineVariant` hairline), plus workspace isolation copy (`Each
cloud computer runs in an isolated environment.`). On unlimited workspaces
  (`limit = 0`, `available < 0`), omit `Available now`, the activity bar, and
  the busy callout. When a finite limit is full (`Available now` is `0`),
  display a status line as iOS `OkouBanner` (`.status`): a page-coloured card at
  the `16dp` chat radius with an `OutlineVariant` hairline, a muted `16dp`
  `schedule` glyph and one `bodySmall` muted sentence, never a tinted fill:
  `All cloud computers are busy. New messages wait until a slot opens.`
- **Manage limit** is an ink (`OnSurface`) text action, never amber.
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

## Computer detail

Selecting a computer opens its detail screen (full screen on phone with
[250ms horizontal slide-over](../shared/motion.md#page-transitions-and-predictive-back);
right pane on wide two-pane layouts with `Select a computer` placeholder when
none is selected). Computers shared with the current member (`Shared with me`)
strictly hide Rename, Delete, Sharing changes, Software updates, and owner host probes.
As iOS `ComputerDetails`, white grouped cards stand on the `groupedBackground`
ground, which the app bar shares; the bar is titled `Computer details` and holds
the `Manage computer` overflow menu, on wide panes too (without Back).

- **Identity card:** the `112dp`-wide computer picture over the computer name in
  Title 3 (`okouTitle3`), the status line, and the session buttons.
- **Help card:** only when no session can open: why (the client needs an update,
  the computer is not connected, or it offers no session), the Mac permission
  guidance for an owned, offline Mac, and `Check connection`, which reads the
  directory and the computer's hosts again.
- **Update card:** for owned computers with a newer release: `Update available`
  (`current → latest`) with an outlined `Update`, or the `running` spinner and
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
  The rows stand in one grouped card. Until the first sample show a loading row (iOS `OkouLoadingRow`: a small
  muted spinner and `Connecting…`); on failure show one muted sentence (never
  red) and offer retry. Read only while the panel is visible and resumed. Stop
  on dismissal or access loss.

### Personal remote sessions

On the computer's card in the list and in its detail, place the session modes as
iOS `ComputerActions` draws them: equal-width themed Material buttons, `48dp`
tall at the `14dp` control radius with `12 × 8dp` content padding, a `16dp`
glyph `6dp` before a `bodyMedium` medium label (iOS subheadline medium), `8dp`
apart, stacking full width above `1.3×` font scale. `Desktop` (`monitor`) is
filled in ink (`OnSurface` with a `Surface` label) and `Terminal` (`terminal`)
sits on the `groupedBackground` fill with a `1dp` edge. A mode waits at `50 %`
opacity while its host is being checked, and is not drawn once its host is known
to be offline.
Show these actions only while the workspace’s existing `computers` switch is
enabled. Retire the viewer if the switch is turned off. Show only modes
advertised by a connection on a computer supporting interactive service
sessions. Enable each owned mode only for a matching online connection.
For a shared computer, confirm reachability and membership on open. Personal
access leaves Agent access unchanged.

Open one full-window viewer over the page it was started from, including on tablets.
Verify the current workspace when required and authorize only the selected
operation. Show `Connecting…` until the host responds. The remote picture's
area is the fixed `mediaScrim`; while it connects, its spinner and any
`Waiting for a display…` text use `mediaForeground`. Other loading spinners
are muted (`OnSurfaceVariant`); the viewer's connecting spinner is iOS's
regular `20dp` size with a `2dp` stroke. A failed or interrupted session shows
its reason in `bodyLarge` and `Reconnect` as the amber primary action, `12dp`
apart in `20dp` padding. As the iOS session header, use the shared small app
bar with Back, the computer name (`titleMedium`) over the session status
(`bodySmall`, muted), the session tools and a `⋮` overflow menu. When the computer
offers both modes, a full-width `Desktop` / `Terminal` segmented control (the
same themed segmented buttons as setup) sits under the bar with `16dp` side
and `8dp` vertical padding, replacing the bar's divider; the mode without a
reachable connection is disabled. Switching releases the previous connection. Keep
the screen private in system previews.

- **Desktop.** Keep `Connecting…` visible while the host waits for
  screen sharing permission (up to 90 seconds). Back cancels the attempt.
  Fit the display without changing its aspect ratio.
  Pinch to zoom and pan the enlarged image.
  In portrait, offer a separate touchpad for relative movement, tap for
  left-click, long press for right-click and two-finger scrolling. Draw it as
  iOS `ComputerTrackpad`: the `nestedFill` layer at the `20dp` card radius with
  a muted `24dp` `monitor` glyph, `Trackpad` (`bodyMedium`) and its help
  (`bodySmall`) in muted text, a `1dp` edge, `12dp` padding and `8dp` spacing. As on iOS it
  sits below the desktop tools, `28 %` of the available height kept within
  `100–232dp`, with `16dp` side and `8dp` vertical insets. Keep
  tracking a drag when it reverses direction and retain fractional movement
  during slow scrolling. Two-finger gestures on the display or touchpad never
  click, even if both fingers lift before zooming or scrolling starts. A
  single tap on the display targets that pixel. Expose the display to accessibility
  services as `Remote desktop`. In short windows prioritize the display.
  Keep the zoomed display in bounds as the window or keyboard changes size.
  Offer keyboard input and fullscreen. Send committed text before subsequent
  keys such as Enter, without forwarding IME composition. Start in control. `View only` stops
  remote input while preserving local zoom. `Take control` enables input.
  Directly under the picture, show iOS's desktop tools in a row with `12dp`
  side padding: equal-width Material text buttons in ink, each a `20dp` glyph
  `4dp` over a `bodySmall` caption (iOS caption), in this order: `Zoom`, which
  doubles the picture around the pointer and then reads `Fit` and shows the
  whole display again (always enabled); `Keyboard`; `Full screen`, in the place
  of iOS's `Landscape`; and `View only` with `lock` or `Take control` with
  `monitor`. Each is at least `48dp`
  tall at the `8dp` radius, Material's disabled state when unavailable. While
  the keyboard is open, a sideways-scrolling strip of shortcut keys (`Esc`,
  `Tab`, arrows) sits at the bottom above the IME: Material buttons at least
  `48dp` square on the `nestedFill` layer with a `1dp` edge at `8dp` corners with
  `bodyMedium` medium labels, `4dp` apart in `8 × 4dp` padding, as the iOS key accessory. In
  fullscreen, the display and Exit fullscreen icons float in one flat capsule
  (the shared [floating surface](../shared/components.md#floating-controls),
  no shadow).
- **Desktop tools.** The `⋮` menu holds these tools, for desktop-only
  computers too. Open each tool in a private shared adaptive panel above the viewer. Back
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
- **Terminal.** Create when no shell exists on first entry, attach
  the only shell or present the shared adaptive `Terminal sessions` panel
  for multiple choices. On refresh, keep the relative order of surviving
  shells, update their titles and append new shells. Use the same name or
  numbered fallback in the picker and the end confirmation. Prefer the last
  shell confirmed by the host on reconnect. Expose
  switch, `New terminal` and `End terminal` here. Use the shared confirmation
  dialog before ending a specific terminal and explain that running commands
  stop for everyone. Back only closes the viewer. Show `View only` until the
  host confirms control. As the iOS terminal banner, a row above the terminal
  (`16dp` side padding) shows `View only` in `bodyMedium` with an outlined
  `Take control` at its trailing edge until control is confirmed. Offer native
  IME, hardware
  keys and a scrollable shortcut strip of the same keys as the desktop; a
  latched `Ctrl` takes the pressed fill and an `Outline` hairline, never amber.
  In the sessions panel, `New terminal` is outlined, `End terminal` a red text
  action, and `This terminal is unavailable.` a muted status line. Only the controller sends input or size changes.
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

- The row's value names the effective control policy: `Ask every time`, `Always
allow`, until when a timed grant lasts, `Partial access` (some services
  allowed), or `Blocked`.
- The row opens the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  (iOS `ComputerAccessSheet`) with grouped rows: `Ask every time` (or stopping
  the current access and asking again), the workspace-permitted durations, each
  with a chevron, and `Block access`. Asking and blocking apply at once.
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

- **Sharing panel:** Mixed form sheet with one grouped card of check rows
  for `Only me`, `Workspace`, and `Selected members` (expanding a
  multi-select leading-control `Checkbox` list of other workspace members loaded
  on open with a `250ms`-delayed static skeleton, or showing `Couldn’t load
members` on read failure). Enable `Save` only when the audience changed and is
  valid (at least one member selected for `Selected members`). Trigger
  reverification only when expanding the audience (`Only me` → members/org,
  members → org, or adding new members), never when narrowing. Keep the sheet
  open on save failure and display the error (`Couldn’t save sharing changes.
Your changes are kept.` or `Still closing previous access. Try again
shortly.`) inline in the `Error` status row `8dp` above the actions; restore
  focus to the `Sharing` row on dismiss or save.
- **Rename dialog:** A Material dialog (iOS uses an alert) with a single-line outlined text field (`1..120` trimmed
  characters) using shared rename form validation (`Enter a name.` / `Name is
too long.`), enabling `Save` only when trimmed text differs from the confirmed
  name. Keep the dialog open on save failure with inline supporting text
  (`Couldn’t save. Your changes are kept.`), keep it open with edits
  intact if the user typed a newer name while a save succeeded, and restore
  focus to the `Manage computer` button when dismissed or saved.
- **Delete confirmation:** Destructive shared confirmation dialog explaining
  that linked agent access will be revoked (`Delete <name>?`, `Delete` in
  `Error`). On confirmed deletion, remove the computer from the directory and
  return to the catalog (phone) or placeholder (wide). On failure or pending
  revocation (`Still closing previous access. Try again shortly.`), keep the
  confirmation dialog open and show the error inline in `actionStatus`; restore
  focus to the `Manage computer` button on cancel.

## Verification

- Check first and additional computer setup, shared-only and filtered lists,
  both systems, Mac permission help, quota, retry, concurrent registrations,
  offline results and return to the original directory.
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
  `Computers` group, and `All` / `My computers` / `Shared with me` scope filter.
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
- Compare with iOS in light and dark: no amber outside a primary commit (the
  ink `Desktop`, outlined secondary actions, ink text actions), the
  green online dot, the centred identity header, stacked session modes at large
  font sizes, desktop tools and shortcut keys, and the scrim behind the remote
  picture while it connects.

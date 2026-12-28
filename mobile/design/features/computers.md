# Computers

Full-window interactive remote desktop and terminal sessions live in
[Remote sessions](remote-sessions.md).

## Catalog

Both platforms group linked devices under `My computers` (showing linked owned
computers `used / limit` in the section heading when a workspace limit applies)
above `Shared with me`—sorting entries within each section by recent session
access (tie-breaking by numeric display name)—probe live online/offline presence
only for owned
computers while the directory or detail is visible and resumed (never probing
owner host presence for `Shared with me` computers, and isolating per-host
failures so rows degrade cleanly to their last-seen timestamp), and render one
card per computer (borderless `CardFill` on Android; `Card` on
`GroupedBackground` on iOS; `20`-unit radius, `10` apart, `12` padding and
spacing):

- **Header row (opens detail):** A `56`-wide device illustration without a
  tile (a phone illustration for a linked Android host, a display for shared
  computers and unknown software, a Mac mini illustration when the display name
  contains `mac mini` or the standard Mac illustration for other Okou Desktop
  Macs, or a server for Okou Node), the name on at most two lines,
  the muted status line after a
  `6`-unit dot (`Success` green when online, muted otherwise, omitted for shared
  computers), and a trailing chevron.
- **Session buttons:** Directly under the header row stand the computer's
  [session buttons](remote-sessions.md#entry-and-session-chrome), opening the
  viewer directly over the list without opening detail.
- **Agent access summary:** When the agent currently has access, a muted line
  with a `16`-unit `shield-check` summarizes it (`Agent access · <status>` with
  `Always allowed`, `Until <time>`, or `Partial access`, or `Network access`
  while network forwarding is active). Asking and blocking draw no line.
  On Android, a [saved change awaiting confirmation](#agent-access-policy)
  keeps the line visible with its sync status.
- **Empty directory:** Shows `Connect your first computer`, supporting sentence
  `View your desktop, use a terminal or let your agent work on your computer.`,
  and a primary filled `Connect a computer` button (or the workspace computer
  limit notice when full).

A linked Android host uses the phone illustration in the directory and detail
header (small icon slots such as search results and notifications keep the
monochrome `smartphone` glyph). It counts toward the owner's device limit. Show
presence, last seen, rename, and delete. Show the owner's
[agent access policy](#agent-access-policy) when provided and offer **Stop
network access** while forwarding is active. Keep desktop and terminal sessions,
computer updates, and sharing off the phone entry.

### This phone on Android

Show **This phone** in its own top section above **My computers** in the
unfiltered `All` and `My computers` lists in every Android build, driven by
local installation state without waiting for workspace readiness or the remote
directory. It uses no slot until registration. While the top **This phone**
section is shown, keep this installation's card in place across unlinked,
linked, online, paused, offline, and unlinking states (showing the server name
when linked or the device model before linking, and showing the agent access
summary line whenever an active grant applies), exclude only this installation's
owned Android host from **My computers** below (leaving any other linked Android
phones in **My computers**), and annotate a finite **My computers** quota as
`used / limit · includes this phone` while this phone occupies a slot. When
searching, collapse the top section and match this phone inside **My computers**
with the `· This phone` label; hide it in `Shared with me`. A matching name or a
shared row never gets local controls. The active workspace is implicit.

- The grouped detail header uses the phone illustration, device name, local status
  and actions. Only a ready host is online. A connecting host can be
  cancelled. A reconnecting host stays stoppable. Keep the filled **Go
  offline** and outlined **Pause** actions together, stacked for narrow
  layouts and large text. Pausing retains the original deadline.
- Confirm the first slot use in a sheet. Duration defaults to one hour, with
  30 minutes and four hours as alternatives. If a refreshed directory confirms
  another client removed this phone, ask again before using a new slot. Keep
  the open detail on this phone when its ID changes. Once removal is confirmed,
  stop any session or pending start for the removed device, dismiss any open
  unlink confirmation and hide both **Unlink** actions and the slot note.
  Later refreshes without the old device must let a newly confirmed start
  proceed. A failed or superseded directory read preserves the last confirmed
  link state. The connection group shows the
  local cutoff time and live connection count. Choosing another duration
  resets the cutoff from now. Going online grants no access. Keep revocation
  available while identifying this phone and afterwards. Offer new access
  durations once this phone's link state is known and healthy. Show
  **File access** with the folder count or **None added** even while offline.
  Explain that local network access is unavailable. Omit the local Android
  version row.
- Ask for notification permission on activation. Background sessions show
  status, cutoff and **Go offline** in a private notification. Explain that
  dismissing it takes this phone offline immediately. While starting, show
  **Cancel** and explain that dismissal cancels the start. Dismissal on
  supported systems and blocking notifications for Okou or **This phone**
  end the session. If the notification cannot be shown, offer an explicit in-app
  session that ends when the last window leaves the foreground. If this
  choice needs a slot confirmation, the sheet explains that leaving the
  app or locking the screen takes the phone offline.
- Only when online with a background session and Android explicitly reports
  a background restriction, replace the usual background note below the
  controls with **Background activity restricted**. Explain the risk of
  disconnection. **Open settings** opens Okou's app info. **Not now** folds
  the warning into **Background activity · Restricted** in **Connection** for
  this session, including pauses and reconnects. That row opens a sheet
  recommending **Optimized** first. Mention **Unrestricted** and its battery
  cost only for recurring disconnects. Leave device-wide Battery Saver alone.
  Recheck on return. Keep the previous presentation if still restricted and
  remove both entry points otherwise. Never restart or extend a session or
  change access as a result of visiting settings.
- Going offline needs no confirmation. It retains the link and slot. The
  inline **Unlink** action in the offline slot note opens the same destructive
  confirmation as the overflow menu. On cancellation, return keyboard focus
  to the entry that opened the dialog once it is available again. Cancel the
  return if the phone is no longer linked or the user focuses another control
  in the list or detail pane while waiting.
  Keep a failed removal retryable. Remove the entry only after confirmed
  deletion. If the phone then fails to clear its saved link, keep the detail
  open and retry only local cleanup.
  Switching workspaces, signing out and expiry end the session. Opening the
  page never restarts it.

#### File access on this phone

- While reading folders, show the grouped folder layout and reserve the
  bottom action area. Keep the chevron slot at the end of each row and
  move the access value below the folder source on narrow cards or at
  large text sizes, just as in the loaded list.
- Open **File access** from the local phone detail. Use the grouped settings
  page and standard Back action. For an empty list, show the Okou carrying a
  folder illustration, a brief explanation and **Add folder**. With folders,
  show each name, storage provider and access level, keep **Add folder** below
  the list and omit the illustration. Use text with icons for unavailable
  locations. Allow long labels and large text to wrap. While offline or
  paused, explain that access has stopped and link back to **This phone**.
  When online, link to **Agent access** for a confirmed ask or block policy.
- If the folder list fails to load, show `Couldn’t load folders` above one
  `Try again` button. Keep individual folder errors with the affected action.
- If a shared folder keeps its system permission after a rename, show its
  new name on refresh. Keep the same access settings and ongoing transfers.
- **Add folder** opens the Android folder picker. Confirm the folder and its
  subtree in an Okou sheet before sharing. Cancelling either step leaves
  existing access intact. Reject duplicates and parent/child overlaps. An
  authorized agent can only use these folders when the phone is online.
  Selecting a folder grants no chat access by itself.
- Offer **Read only** at confirmation and in folder details. Default to read
  and write when the system grants it and files can be replaced atomically.
  Explain that agents can read, edit and replace files, create and rename
  files and folders, move them between writable selections on the same
  storage, and permanently delete folders with their contents. This uses
  the existing read and write choice. When storage cannot support
  atomic writes, show a locked read-only row with the reason. Enabling read-only
  stops pending changes and leaves reads available. Show ongoing reads and
  writes on the folder and in its sheet.
- Keep an inaccessible folder in the list. For lost permission, **Select
  again** requires the original folder and retains the read-only choice.
  For temporary storage failures, offer **Retry**. **Remove folder** works
  offline and with lost permission. Confirm that transfers stop and files
  stay on the phone. Leave other workspaces' selections intact.
- Pausing, going offline, expiry and leaving the workspace stop transfers.
  The selection persists on this installation for this workspace until
  removal or unlinking. The chat file picker remains separate.

### Platform differences (Catalog)

- **Android:**
  - Hosted inside the `Computers` category of
    [Workspace search](workspace-search.md) using the shared search bar
    (matching device display names and connection names), individual computer
    cards (segmented rows are used only under `My active chats` below), and the
    [ten-minute catalog memory cache](../shared/state-and-feedback.md#catalog-memory-cache).
    Refreshes an open directory once on foreground return, and invalidates
    immediately after realtime remote-device updates, owned host-presence
    changes, resync, or conversation approval card changes.
  - Exposes a scope filter (`All` / `My computers` / `Shared with me`) inside
    the trailing `list-filter`
    [secondary-filter menu](../shared/components.md#search-bars-and-filters),
    tinting the filter button when narrowed to `My computers` or
    `Shared with me`.
  - **Default `All` (blank query):** Shows `This phone`, then `My computers`
    (`used / limit`, or `used / limit · includes this phone` when this phone is
    linked), then `Shared with me`, then
    [Okou Cloud Computers](#okou-cloud-computers). While computers load or fail,
    the skeleton or failure stands in their place between `This phone` and the
    cloud card. Hides `This phone` when a search query is active or scope is
    narrowed to `Shared with me`, and hides Okou Cloud Computers whenever a
    search query is active or scope is narrowed.
  - Card status also displays `Update available` or `Updating…` when applicable.
  - **Additional empty states:** `No shared computers` when `Shared with me` is
    empty (offering tonal `Show all computers` to reset scope to `All`), and
    `No matching computers` with tonal `Clear search` when a search returns no
    matches.
- **iOS:**
  - Accessed from Settings → Connections → `Computers` (`monitor` icon) and
    Composer `+` → `Computers` (in an active workspace chat composer), with
    pull-to-refresh and foreground refresh.
  - Does not include directory search, scope filtering, or Okou Cloud Computers.
  - Offline or status-unavailable owned cards replace session buttons with a
    full-width `Check connection` (when offline) or `Try again` (when status
    unavailable) retry button. Tapping a session button while reachability is
    still verifying shows a 3-second `Checking connection…` row paired with
    `Cancel`.

## Connect a computer

Both platforms check the workspace computer limit (counting each owned computer
with a connection once, separately from cloud concurrency) before showing
`Mac` and `Linux` setup instructions, ask members to sign in to the same account
and workspace as on the phone, and compare `Check connection` results against
the baseline connections confirmed at setup entry (ignoring Android hosts,
reconnecting an existing computer, or receiving a share). When no newly linked
computer is detected, display the muted `OnSurfaceVariant` note (never red)
`No new computer found. Check the workspace and try again.` (or
`Couldn’t check the connection. Try again.` on read failure), preserving the
instructions.

### Platform differences (Connect a computer)

- **Android:**
  - When the member can access the workspace directory and the query is blank in
    `All` or `My computers`, offers a trailing `Connect`
    [`TextButton`](../shared/components.md#tool-directories-and-actions) with
    `plus` beside the `My computers` heading (keeping this heading when only
    shared computers exist in `All`), or primary `Connect a computer` below the
    empty directory message. Keeps either action visible but disabled until the
    workspace is ready; keeps search and `Shared with me` focused on their
    results.
  - Opens `Connect a computer` in the
    [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs),
    confirming the current list before showing installation steps. Closing
    returns to the directory and restores keyboard focus to the entry action.
  - Switches `Mac` or `Linux` with full-width Material segmented buttons themed
    as the shared segment control (`48dp` capsule on `segment-track`, selected
    segment on `segment-selected`, borders in the track color so no seams show,
    no check mark so both segments keep their width, `bodyMedium` medium labels
    in `OnSurfaceVariant` until selected; starts on Mac and preserves selection
    during refresh and resize). Copies links or commands only on request; each
    command sits in the shared code-block surface (`FieldFill`, `8dp` corners,
    monospace text, muted `16dp` copy glyph in a `48dp` target).
  - **Mac:** Under the setup illustration (`208 × 144dp` at most), provides the
    Okou Desktop download for Apple silicon and macOS 14 or later, plus System
    Settings → Privacy & Security instructions for Screen Recording and
    Accessibility (repeated in the detail of an owned, offline Mac running Okou
    Desktop, since offline status alone cannot identify a missing permission).
  - **Linux:** Under the server illustration (`100dp` tall), provides separate
    copyable commands to install Okou Node, sign in via the printed link, and
    start the user service, explaining foreground execution without a systemd
    user service and that headless servers offer Terminal only.
  - **Check connection:** Keeps the baseline across tabs, retries, foreground
    returns, and live updates. Keeps the action in place while checking
    (`Check connection`, or `Try again` when the first read failed before steps
    appeared). Shows all newly linked computers above the steps (even if a new
    registration filled the last slot) using the directory's status and rows;
    selecting a result closes setup and opens its detail without granting
    access. Leaving the catalog or losing directory access closes setup.
- **iOS:**
  - Opened from the top-trailing `+` toolbar button (or `Connect a computer`
    when `My computers` is empty) as a pushed `Connect a computer` page with a
    native segmented `Mac` / `Linux` picker and numbered steps inside a grouped
    card (`208 × 144pt` max Mac illustration; `100pt` tall Linux server
    illustration).
  - Mac steps instruct signing in to Okou Desktop with the same account and
    workspace and enabling Screen Recording and Accessibility in Privacy &
    Security (no direct download link). Linux step 1 directs the member to open
    Okou on the web to copy and run the Linux command under Connect a device
    rather than rendering inline CLI commands.
  - `Check connection` (primary filled button showing a spinner while active)
    dismisses the setup page back to the directory as soon as any newly linked
    non-Android computer is detected; otherwise displays the muted note below
    the button.

## Okou Cloud Computers

Currently implemented on Android. Display Okou Cloud Computers (`cloud` icon) as
an overview card below the computers of the unfiltered `Computers` tab when the
search query is empty: a Material filled card at the large (`20dp`) radius in
`CardFill`, `16dp` padding:

- **Header:** `Okou Cloud Computers` with supporting explanation
  `Each running chat uses one cloud computer from your workspace.` Google Play
  installs show the same usage information without a management action. In the
  website APK and debug builds, workspace admins on finite-limit plans see a
  trailing `Manage limit` `TextButton` with `arrow-up-right` (hidden while
  failed or when workspace concurrency is unlimited) opening the workspace
  Computers web page via
  [Authenticated first-party in-app WebView](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview)
  (falling back to Custom Tabs and showing `Couldn’t open a browser.` on launch
  failure).
- **Concurrency summary:** Top-aligned tabular-digit KPIs (`headlineSmall`
  `Medium` `OnSurface` numerals, or `titleMedium` `Medium` when stacked, paired
  with `8dp` legend dots matching the 3-segment bar for `Working for you`,
  `Other members`, and `Available now` when a finite limit applies), followed on
  finite-limit plans by a `6dp` capsule 3-segment activity bar using `Running`
  sky (working for you), `QuietMark` grey (other members), and the neutral
  selected track (available capacity; its legend dot adds an `OutlineVariant`
  hairline), plus workspace isolation copy
  (`Each cloud computer runs in an isolated environment.`). On unlimited
  workspaces, omit `Available now`, the activity bar, and the busy callout. When
  all finite slots are busy (`Available now` is `0`), display a status banner:
  a `TonalFill` card at the `16dp` chat radius, a muted `16dp` `clock` glyph,
  and one `bodySmall` muted sentence, never a colored fill:
  `All cloud computers are busy. New messages wait until a slot opens.`
- **Manage limit** uses the shared [text button](../shared/components.md#tool-directories-and-actions) style.
- **My active chats:** List the current member’s locally synchronized running
  chats below the Cloud Computers card (staying visible even while cloud
  concurrency is loading or failed) with the count beside the heading. Each
  clickable segmented row shows the shared `14dp` breathing `Running` sky dot
  and spreading ring (in a `16dp` canvas on the shared `2.4s` wave clock), chat
  title, and trailing `chevron-right`; tapping opens the conversation (Back
  restores `Computers` and
  row focus). When no chats are running and `Working for you` is `0`, show
  `No active chats right now.`. Show cloud usage and the count of visible chats
  independently, even when they differ.
- **Independent degradation:** Load cloud concurrency independently from the
  remote devices directory, refreshing on tab entry, foreground return, resync,
  workspace run-queue changes, and chat-activity updates. If the concurrency
  read fails without a cached snapshot, show
  `Couldn’t load cloud computer status` inside the Cloud Computers card while
  keeping linked computers usable (no manual retry button).

## Computer detail

Selecting a computer opens `Computer details` on `GroupedBackground` with
grouped white cards. Computers shared with the current member (`Shared with me`)
strictly hide Rename, Delete, Sharing changes, Software updates, and owner host
probes.

- **Identity card:** Centered `112`-wide computer illustration over the computer
  name in `Title 3` (`20` SemiBold), the status line, and the session buttons.
- **Help card:** Shown conditionally when no session can open (or when macOS
  Screen Recording / Accessibility permissions are missing on iOS): explains why
  (the client needs an update, the computer is not connected, Mac permissions
  are missing, or it offers no session) and offers `Check connection` to refresh
  the directory and host status.
- **Agent access:** A `shield-check` row (`Computer access` with the current
  policy and a chevron; on iOS, titled `Network access` without a control-policy
  value when only network forwarding is active), `Stop network access` (shown as
  a second row below `Computer access` on Android, or inside the access choices
  sheet on iOS while network forwarding is active), and the scope footnote
  explaining that the setting applies to the agent across chats without
  restricting personal use. See
  [Agent access policy](#agent-access-policy).
- **Connection details:** `System`, `Client` (product and version), `Sharing`,
  and `Last seen` while an owned computer is not online. Individual connections
  are not listed one by one.
- **Manage computer menu:** Holds owner management actions (`Rename` and
  destructive `Delete`, omitted on `Shared with me` computers; plus `New chat`
  and `System usage` on Android) and hides the menu button when no eligible
  actions remain (so it is always hidden on `Shared with me` computers on iOS,
  while Android keeps it whenever `New chat` or `System usage` is available).

### Platform differences (Computer detail)

- **Android:**
  - Show the loading picture, name, status and session action area in the
    same inset card as the computer identity. Reserve one line for the name
    and one for the status badge, including its dot. Measure both session
    buttons at the current text size, including when they stack.
    Keep their labels and actions hidden until the computer is available.
  - Full screen on phone with
    [360ms horizontal slide-over](../shared/motion.md#page-transitions-and-predictive-back);
    right pane on wide two-pane layouts with `Select a computer` placeholder
    when none is selected. The top bar shares `GroupedBackground` and holds the
    `Manage computer` overflow menu (on wide panes too, without Back).
  - Shows the [Update card](#software-updates) for owned computers with a newer
    release (`Update available`, `current → latest`, tonal `Update`, or
    `Running` spinner with `Updating…` in flight).
  - `Sharing` in `Connection details` opens the editable
    [Sharing panel](#sharing-rename-and-delete) when the member may change it.
  - When returning to `Update`, `Sharing`, or the access row, wait until the
    original control is enabled before restoring keyboard focus. Cancel the
    return if the action disappears or the user focuses another control in
    either pane.
  - `Manage computer` menu lists `New chat` and `System usage`, a separator,
    then `Rename computer` and destructive `Delete computer` for owned
    computers.
- **iOS:**
  - Pushed grouped form inside Settings or the composer Computers sheet (showing
    `This device is unavailable.` when the computer disappears).
  - Identity card adds a **`View only`** desktop button beside `Desktop` and
    `Terminal`.
  - Embeds an inline **`Live usage`** dashboard section directly below the
    identity card whenever the computer is reachable and advertises resource
    monitoring (see [New chat and system usage](#new-chat-and-system-usage)).
  - Does not include an update card/dialog (uses the Help card copy
    `"Update Okou on this computer to connect."`), `New chat`, or a sharing
    editor (`Sharing` in `Connection details` is read-only: `Only me`,
    `Workspace`, `Selected members`, or `Shared with me`).
  - Trailing `ellipsis` `Manage computer` toolbar menu (owned computers only)
    contains `Rename device` and destructive `Delete device`.

### New chat and system usage

- **Android:**
  - Uses the workspace Computers switch for both actions, standing first in the
    `Manage computer` menu. The menu's button shows a spinner while a chat
    opens; a chat that could not open says so inside the identity card.
  - **New chat:** Opens the current workspace’s new chat with a removable
    [computer mention](composer.md#at-sign-mention-suggestions). Offered for
    owned and shared devices with a linked connection, even when offline, while
    preserving any existing draft and destination and leaving sending and access
    decisions to the member.
    [Chrome profiles](composer.md#at-sign-mention-suggestions) are optional;
    choosing profiles in the composer uses existing Computer Control on a
    supported Mac. Opening a computer or starting a chat never requests Chrome
    profiles or changes access.
  - **System usage:** Opens the
    [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
    for computers advertising resource monitoring. Requires an online connection
    for owned computers and checks shared access when opening. Shows CPU usage,
    used and total memory, used and total home disk, and download and upload
    rates, using a dash (`—`) for missing data and stable, wrapping label/value
    rows in one grouped card. Until the first sample, shows a quiet loading row
    (small muted spinner and `Connecting…`); on failure shows one muted sentence
    (never red) and offers retry. Reads only while the panel is visible and
    resumed, stopping on dismissal or access loss.
- **iOS:**
  - `New chat` from Computer details is not yet shipped on iOS.
  - Resource monitoring renders inline inside `Computer details` as the
    **`Live usage`** section (when reachable and supported) rather than in a
    separate panel: three progress meters (`CPU` with core count, `Memory` with
    used/total, and `Disk` with used/total; stacking vertically at accessibility
    Dynamic Type sizes), followed by a `Network` card showing connection path
    (`Direct` or `Relay`) and latency, live download (`arrow-down` sky) and
    upload (`arrow-up` green) throughput, and a `Last 30 seconds` dual-line
    sparkline. Streams only while the app is active; on failure displays
    `Try again` and footer `Couldn’t load resource usage.`.

### Agent access policy

- The `Computer access` row's value names the effective control policy:
  `Ask every time`, `Always allowed`, until when a timed grant lasts, `Partial
  access` (some services allowed), or `Blocked`.
- Opening the row presents grouped choices (`shared adaptive panel` on Android;
  medium/large sheet on iOS): `Ask every time` (or stopping the current access
  and asking again), the workspace-permitted durations (each with a chevron),
  and `Block access` (plus `Stop network access` on iOS while network forwarding
  is active, dismissing only after a successful write). Asking, blocking, and
  stopping network access apply at once.
- Choosing a duration first advances the sheet/panel to `Allow agent access?`:
  the computer, the duration, and what the agent will be able to do. Only
  `Confirm access` grants it; `Choose a different duration` and Back return to
  the choices. On Android, restore keyboard focus to the selected duration
  if it is still offered. If the choices are temporarily disabled, wait
  until they are enabled again. After applying a choice, return keyboard focus
  to the access row once the save finishes.
- Granting access triggers workspace reverification when required; revoking
  access (`Ask`, `Block`, `Stop network access`) does not.
- **Android:** Surfaces workspace duration limit rejections
  (`Choose a shorter access duration.`), pending revocation
  (`Still closing previous access. Try again shortly.`), and save failures
  (`Couldn’t save the access policy change.`) via one pane Snackbar.
  Show the duration warning immediately. The permitted choices update
  when the directory [refreshes](../shared/state-and-feedback.md#automatic-retries).
- **Android:** After a successful save, show `Saved, syncing…` in place of
  the previous access value for that computer in the list, search and detail.
  If the refresh fails, show `Saved, access unconfirmed`. Keep revocation
  available in both states. Show the effective policy and any expiration
  time once the directory confirms them.
- **iOS:** Surfaces write errors inline in destructive red inside the access
  sheet or detail form, and updates live remaining-time labels every second.

### Software updates

Currently implemented on Android for interactive remote and manual updates (on
iOS, outdated computers surface the Help card message
`"Update Okou on this computer to connect."` without an update card or dialog):

- **Confirmed online with remote update support:** Tapping `Update` opens a
  shared confirmation dialog (`Update <name>?`, `vCurrent → vLatest`, warning
  that active sessions may interrupt briefly, `Cancel` / `Update`). Confirming
  locks the version badge to `Updating…` until the computer re-registers on the
  new version. Surface offline/stale rejections
  (`Computer is offline or already updated.`) and delivery failures
  (`Couldn’t confirm the update request.`) via Snackbar.
- **Offline, unconfirmed presence, or manual update only:** Tapping `Update`
  opens the same shared confirmation dialog with a non-question title
  (`Update <name>`) and a single `Close` action explaining that the computer
  must be online to update remotely, or providing manual update instructions for
  Okou Desktop or Okou Node.

### Sharing, rename, and delete

- **Android:**
  - Keep the open `Sharing` or `Rename` panel, edits, and selection when the
    window resizes or the device rotates. An active save continues once. Close
    the panel when leaving the computer or losing the permission needed to edit
    it.
  - **Sharing panel:** Mixed form sheet with one grouped card of check rows for
    `Only me`, `Workspace`, and `Selected members` (expanding a multi-select
    leading-control `Checkbox` list of other workspace members loaded on open
    with a `250ms`-delayed skeleton). Apply the
    [shared read rules](../shared/state-and-feedback.md#content-reads)
    while the panel is open. Keep valid selections as members refresh.
    If loading fails without a list, show `Couldn’t load members` inline.
    If refreshing a previous list fails, even when that list is empty, show
    `Couldn’t refresh. Showing the last loaded members.` in the panel’s
    floating feedback bar.
    Enable `Save` only when the audience changed and is valid
    (at least one member selected for `Selected members`). Trigger
    reverification only when expanding the audience (`Only me` → members/org,
    members → org, or adding new members), never when narrowing. Before
    reverification and each write, check that the same panel is open and the
    effective selection and confirmed audience still match what the owner saw
    when saving. If either changed, skip the write and keep any remaining edit
    available to save again. Member order and unrelated updates do not affect
    the save. Keep the sheet and its edits on save failure and display the error
    (`Couldn’t save sharing changes. Your changes are kept.` or
    `Still closing previous access. Try again shortly.`) inline in the `Error`
    status row `8dp` above the actions. Restore focus to the `Sharing` row on
    dismiss or save.
  - **Rename dialog:** A Material dialog titled `Rename computer` with a
    single-line outlined text field. Trim ECMAScript whitespace and require
    1–120 Unicode code points (`Enter a name.` / `Name is too long.`). Enable
    `Save` only when the valid name differs from the trimmed confirmed name.
    Keep the dialog open on save failure with inline supporting text
    (`Couldn’t save. Your changes are kept.`), keep it open with edits intact if
    the user typed a newer name while a save succeeded, and restore focus to the
    `Manage computer` button when dismissed or saved.
  - **Delete confirmation:** Destructive shared confirmation dialog titled
    `Delete <name>?` with message `"This permanently deletes the computer and
    all its connections."` and `Delete` in `Error`. On confirmed deletion,
    remove the computer from the directory and
    return to the catalog (phone) or placeholder (wide). On failure or pending
    revocation (`Still closing previous access. Try again shortly.`), keep the
    dialog open and show the error inline in the dialog status slot; restore
    focus to the `Manage computer` button on cancel.
- **iOS:**
  - `Sharing` is displayed read-only inside `Connection details` (`Only me`,
    `Workspace`, `Selected members`, or `Shared with me`); audience editing is
    not yet shipped on iOS.
  - **Rename alert:** Native alert titled `Rename device` (`Device name` text
    field, `Cancel` / `Save`; currently differs from Android’s `Rename
    computer`), validating nonblank trimmed names within length limits
    and surfacing save errors inline in the detail form.
  - **Delete alert:** Native destructive alert titled `Delete <name>?` with
    message `"This permanently deletes the device and all its connections."` and
    destructive `Delete device` action (currently differs from Android’s
    `Delete computer`), dismissing detail back to the directory on confirmation.

## Verification

- On Android, check the computer picture keeps its position on cold opens in
  both pane sizes. With large text, check that a one-line name and status
  keep the stacked Desktop and Terminal actions in place. Check folder
  loading gives way to the list or empty state.
- Verify `My computers` (`used / limit`) above `Shared with me`, recent-access
  sorting within each section, owned host live
  presence probing (never probing shared hosts), isolated per-host degradation,
  the `20`-radius computer card (including the Mac mini, standard Mac, display,
  server, and phone illustrations), Android host (phone illustration, owner
  access policy and network revocation where applicable, no desktop, terminal,
  or sharing controls; on Android, fixed top `This phone` section independent of
  workspace readiness, filtering only this phone from `My computers`, and
  `used / limit · includes this phone` when linked), `Connect a computer`
  baseline checking with
  `No new computer found. Check the workspace and try again.`, two-step
  `Allow agent access?` duration confirmation (reverification on grants only),
  and strict `Shared with me` read-only gating on both Android and iOS.
- On Android, go back from the duration review with both Back and
  `Choose a different duration`. Check the originating row with a keyboard
  and verify that touch leaves it unfocused. Neither action grants access.
  If the workspace rejects a duration, check the warning and the updated
  choices after refresh.
- On Android, grant access and revoke it while the directory is refreshing.
  Verify the list and detail agree during sync, after a refresh failure and
  when the updated access value arrives.
- In a two-pane layout, open access with search still focused behind the
  dialog. Cancel and verify that focus returns to the access row. Then move
  focus to search while access is being saved and verify it stays there when
  the write finishes. Repeat with search already focused behind the dialog.
  Move to a category tab during the save and verify the tab keeps focus.
  With no matching computers, repeat the move to the empty state's
  `Clear search` button and verify it keeps focus when the save finishes.
- On Android, cancel an update while the action is temporarily disabled.
  Check that focus returns when `Update` becomes available again. Repeat
  after moving focus to Back and verify that Back keeps focus. With sharing
  still saving, move from `Computer access` to `Stop network access` within
  the detail page. Check that focus stays on the latter when the save finishes.
- On Android, check empty, populated and unavailable folder states on a narrow
  screen with large text. Retry a failed list read. Cancel at the picker and at
  confirmation. Rename a shared folder without losing permission, return and
  check its name and access level.
  Reopen it, verify read-only behavior, renew lost permission and remove it
  during a transfer. Verify its original documents remain intact.
- On Android, open a cached phone before its local identity resolves. Verify
  revocation stays available and grant durations appear once the link state
  is known and healthy, including for this phone.
- Verify the notification explains dismissal while starting, online and
  reconnecting. Check the restriction warning, **Not now**, the settings
  sheet and return with and without a restriction. Check that the warning
  and row are absent while paused, reconnecting, in-app only or offline.
- On Android, remove this phone from another client with the unlink dialog open.
  Verify that a failed refresh keeps **Go online** available without the old
  management actions. Reconnect on the same page and check that revocation,
  rename, and unlink affect the replacement device.
- On Android: verify `Computers` catalog entry, `All` / `My computers` /
  `Shared with me` scope filter, Okou Cloud Computers KPIs/bar/busy callout/
  `My active chats`, and independent partial failure without blocking linked
  devices; verify `Connect a computer` (before and after workspace preparation,
  Mac download + Linux copyable commands, quota limit, baseline comparison,
  concurrent registrations, `OnSurfaceVariant` check failure, loss of directory
  access); verify `System usage` (`OnSurfaceVariant` failure + `Try again` +
  pause cleanup), `New chat`, rotation while editing name or sharing audience,
  remote/manual software updates, `Sharing` recovery with selections intact,
  expansion-only reverification, `Rename computer`, `Delete computer`,
  and `320dp` / `200%` / light & dark /
  RTL layouts (accented `Manage limit`, green online dot, centered
  identity card, stacked session buttons at large font sizes).
- On iOS: verify Settings → Connections → `Computers` and Composer `+` →
  `Computers` entry, offline `Check connection` /
  `Try again` buttons and 3s `Checking connection…` +
  `Cancel` wait state, pushed `Connect a computer` flow (Mac + Linux Web
  guidance), detail `View only` launch button, inline `Live usage` dashboard
  (CPU/Memory/Disk meters, 30s dual-line network sparkline, Direct/Relay latency,
  accessibility stacking), read-only `Sharing` row, and native `Rename device` /
  `Delete device` alerts.

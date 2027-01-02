# Computers

Use the directory for connected devices, session entry, agent access and cloud
capacity. [Remote sessions](remote-sessions.md) covers the viewer after launch.

## Catalog

Show owned devices above `Shared with me`. Sort each section by recent session
access, breaking ties by name in natural numeric order.

- **Android** opens the `Computers` category of
  [Workspace search](workspace-search.md). Match display and connection names.
  Offer `All`, `My computers` and `Shared with me` in the
  [secondary filter](../shared/components.md#search-bars-and-filters). Keep the
  list or its loading and failure states between
  [This phone](../platform/android/this-phone.md) and
  [Okou Cloud Computers](#okou-cloud-computers) in the default view. Offer
  `Show all computers` for `No shared computers` and `Clear search` for
  `No matching computers`.
- **iOS** opens `Devices` (`monitor`) from Settings or the `+` menu in an
  active chat composer. Use `My devices` for saved and live entries, including
  linked phones. Keep computer-specific names for the Project folder picker.
  Support pull to refresh.
- Use [catalog refresh](../shared/state-and-feedback.md#catalog-memory-cache)
  on return and reflect changes to links, presence and permissions. Check live
  presence only for owned devices while the directory or detail is in use. Show
  last seen for an unreachable device without disturbing others.
- While refreshing, show authorized saved devices in the same cards and order
  as the directory, using available names, host types and recent access. Keep
  the scaled status line and chevron space clear until live data supplies
  status and actions. Refresh silently. On a temporary failure retain the
  cards and show one [refresh notice](../shared/state-and-feedback.md#floating-feedback-and-undo).
  Use `Couldn’t refresh. Showing the last loaded devices.` on iOS and
  `Couldn’t refresh. Showing the last loaded computers.` on Android.
  Even when the saved list of owned computers is empty and up to date,
  wait for live sharing data before showing an empty directory. A confirmed
  response replaces all saved rows, including when empty. Remove saved rows
  on access loss.
- On Android, show the linked phone once under `This phone` and keep other
  phones with the same name in `My computers`. In `All` search, show saved
  name matches with room for one status line so titles stay in place when
  status arrives. Wait for the directory before enabling remote actions or
  showing totals, no matches or an empty shared list.
- When empty on iOS, show `Connect your first device`,
  `Connect a device to use its apps and files in a chat.`
  and a primary `Connect device` button.
- When empty on Android, show `Connect your first computer`,
  `View your desktop, use a terminal or let your agent work on your computer.`
  and a primary `Connect a computer` button.

### Computer cards

Use the [catalog card](../shared/components.md#catalog-cards) surface, with
`12` padding and gaps. A computer has a tappable header and separate session
actions. Pair a `56`-wide untiled illustration with a two-line name, status and
disclosure chevron. Use a phone for Android hosts, server for Okou Node, Mac
mini for matching Mac names, standard Mac for other Desktop Macs and display
for shared or unknown hosts.

Show a status dot on owned devices and include `Update available` or
`Updating…` where applicable. Summarize active access with `shield-check` and
`Agent access · <status>` (`Always allowed`, `Until <time>` or
`Partial access`), or `Network access` during forwarding. Omit the line for
asking or blocked access. On Android, keep it visible while a
[saved change awaits confirmation](#agent-access-policy).

Linked phones use `smartphone` in small slots. Keep presence, last seen,
rename, delete, available owner policy and network revocation. Omit sessions,
computer updates and sharing.

### Session entry

Below the header and on [detail](#computer-detail), offer `Desktop` and
`Terminal` for supported connections. Open the viewer directly from either
surface. An owned mode requires a matching online connection. Confirm
reachability and membership on opening a shared session. Personal sessions
leave agent access unchanged.

- **Android** uses equal `48`-high buttons, `8` apart, stacking above `1.3×`
  font scale. Use `14` corners, `12 × 8` padding and a `16` glyph `6` before a
  Medium body label. Pair `Desktop` (`monitor`, `OnSurface` fill with
  `Surface` label) and `Terminal` (`terminal`, `FloatingControl` fill with
  `OnSurface` text). Dim to 50% while checking and hide offline modes.
- **iOS** adds `View only` on detail. Replace offline owned actions with
  `Check connection`, or `Try again` for unavailable status. A tap while
  checking shows `Checking connection…` with `Cancel` for three seconds.

## Connect a computer

Confirm the current list before showing instructions. Start
with `Mac` and keep the `Mac` / `Linux` selection through refresh and resize.
Ask members to sign in to the same account and workspace. Use an illustration
up to `208 × 144` for Mac or `100` tall for Linux.

- **Android** offers `Connect` (`plus`) by `My computers` for a blank query in
  `All` or `My computers`, even with only shared results. Use the empty-state
  action when appropriate. Disable setup until ready. Open the
  [adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
  and close it on departure or loss of directory access.
- **iOS** opens `Connect device` from the trailing `+` or empty-state action.
  Use numbered instructions, a native segmented picker and a grouped card.
- **Mac** requires Screen Recording and Accessibility in Privacy & Security.
  Repeat the guidance for an offline owned Desktop Mac without assuming a
  missing permission. Android offers a compatible Apple silicon download.
- **Linux** setup covers Okou Node installation, sign-in via the printed link,
  and service startup or foreground use without a user service. Headless hosts
  offer Terminal only. Android uses
  [copyable commands](../shared/components.md#tool-directories-and-actions).
  iOS directs members to `Connect device` on the web.

`Check connection` finds computers first linked since setup opened. Ignore
reconnects, Android phones and incoming shares. Keep the action in place while
checking. Retain instructions with a muted
`No new device found. Check the workspace and try again.` on iOS,
`No new computer found. Check the workspace and try again.` on Android or
`Couldn’t check the connection. Try again.` Offer `Try again` if the initial
read fails.

Android lists all new computers above the steps. Selecting one opens detail
without granting access. iOS returns to the directory on success.

## Okou Cloud Computers

Below the unfiltered directory, show a `cloud` overview card with `16` padding.
Explain `Each running chat uses one cloud computer from your workspace.`
Linked devices do not consume cloud capacity.

- Show `Working for you` and `Other members` as tabular counts. For finite
  plans add `Available now` and a `6`-high segmented bar. Match the `8`-unit
  legend dots to `Running`, `QuietMark` and the neutral selected track with an
  outlined dot. Stack when narrow. Include
  `Each cloud computer runs in an isolated environment.`
- At zero available capacity show a muted `clock` banner,
  `All cloud computers are busy. New messages wait until a slot opens.`
  Unlimited plans omit availability, the bar and the banner.
- For confirmed finite plans, admins on website APK and debug builds get
  `Manage limit` (`arrow-up-right`) opening
  [workspace Computers on the web](../shared/layout-and-navigation.md#authenticated-first-party-in-app-webview).
  Show `Couldn’t open a browser.` on failure. Google Play offers usage only.
- Refresh with chat activity. Keep `Couldn’t load cloud computer status` inside
  the card. Devices and `My active chats` remain usable. Show the visible chat
  count independently, with a running indicator, title and chevron per row.
  Open the conversation and return to its row on Back. Show
  `No active chats right now.` only with an empty list and zero personal usage.

## Computer detail

Use the grouped surface titled `Device details` on iOS or `Computer details`
on Android. Center a `112`-wide illustration over the Title 3 name, status and
[session actions](#session-entry). Reserve their loaded positions while
waiting. Explain unavailable sessions, required updates, offline status or
missing Mac permissions in a Help card with `Check connection`.

Show `System`, `Client` with version, `Sharing`, and `Last seen` for offline
owned computers under `Connection details`. Shared computers omit owner
management, sharing changes and software updates. Hide the menu when empty.
Label it `Manage device` on iOS and `Manage computer` on Android.

- **Android** opens full-screen or in the right pane with `Select a computer`
  when empty. Keep the menu in the top bar. Place `New chat` and `System usage`
  first when available, then a separator and owner actions.
- **iOS** pushes a grouped form inside Settings or the composer sheet. Show
  `This device is unavailable.` if removed. Offer the owner menu in the
  toolbar.

Use
[shared focus restoration](../shared/components.md#press-hover-focus-and-selection)
for menus, confirmations and temporarily disabled controls in either pane.

### New chat and system usage

`New chat` opens a workspace draft with a removable
[computer mention](composer-tools.md#at-sign-mention-suggestions). Allow linked owned
and shared devices even offline. Preserve any draft and destination. Show
progress in the menu button and errors on the identity card. Send, access and
optional [Chrome profile selection](composer-tools.md#chrome-profiles) remain
explicit. Profiles use existing Computer Control on supported Macs.

Show usage on reachable hosts offering monitoring. Check shared access on open.
Stop updates when hidden, inactive or access ends.

- **Android** opens `System usage` in an adaptive panel. Show CPU, used and
  total memory and home disk, download and upload rates. Use wrapping rows and
  `—` for missing data. Start with `Connecting…` and a muted spinner. Offer
  `Try again` with muted failure copy.
- **iOS** places `Live usage` below identity. Stack CPU with core count, Memory
  and Disk meters at large sizes. Show `Network` path (`Direct` or `Relay`),
  latency, download (`arrow-down` sky), upload (`arrow-up` green) and a
  dual-line `Last 30 seconds` chart. Offer `Try again` with
  `Couldn’t load resource usage.`

### Agent access policy

`Computer access` (`shield-check`) applies across chats and leaves personal use
unchanged. Show `Ask every time`, `Always allowed`, the timed cutoff,
`Partial access` for some services or `Blocked`. During forwarding show
`Stop network access` below the Android row or inside the iOS sheet. On iOS,
label a forwarding-only row `Network access` without a policy value.

Offer asking again, permitted durations and `Block access`. Asking, blocking
and stopping forwarding take effect immediately without reverification. A
duration opens `Allow agent access?` with computer, duration and capabilities.
Only `Confirm access` grants access, with workspace reverification if required.
`Choose a different duration` and Back return to choices.

On Android, show `Choose a shorter access duration.` immediately when the
workspace rejects a duration. Update choices on the next
[directory refresh](../shared/state-and-feedback.md#automatic-retries).
Use one pane Snackbar for this warning, `Still closing previous access. Try again shortly.`
or `Couldn’t save the access policy change.`

After a successful Android save, replace the previous value in the list,
search and detail with `Saved, syncing…` or, if the refresh fails,
`Saved, access unconfirmed`. Keep revocation available in both states.
Show the effective policy and any expiry once the directory confirms them.

On iOS, keep errors inline in red, dismiss only after success, show temporary
expiry as `Until <time>`, and switch back to `Ask every time` promptly on
expiration.

### Software updates

For owned computers with a newer release, Android shows `Update available`,
current → latest and tonal `Update`. Online remote updates ask `Update <name>?`
with both versions, an interruption warning and `Cancel` / `Update`. Show
`Updating…` until the new version connects. Report
`Computer is offline or already updated.` or
`Couldn’t confirm the update request.`

For offline, unconfirmed or manual updates, use `Update <name>` with online
requirements or Desktop or Node instructions and `Close`. On iOS the Help card
says `Update Okou on this computer to connect.`

### Sharing, rename, and delete

Use
[shared forms and confirmations](../shared/components.md#menus-panels-and-confirmation-dialogs).
Keep edits and selections on resize and close the editor on departure or loss
of permission.

- `Sharing` shows `Only me`, `Workspace`, `Selected members` or
  `Shared with me`. In the Android owner sheet follow the
  [sharing edit rules](sharing.md#sharing-edits).
  `Selected members` requires at least one other member. On refresh keep
  selected members who are still eligible. Follow the
  [shared read rules](../shared/state-and-feedback.md#content-reads) while
  the sheet is open. Without a list, show
  `Couldn’t load members` inline on failure. With a prior list, even an empty
  one, show `Couldn’t refresh. Showing the last loaded members.` in the
  panel’s floating feedback bar.
  Reverify only expansions, including added members. Keep edits with
  `Couldn’t save sharing changes. Your changes are kept.` or the pending
  revocation message. The iOS row is read-only.
- For `Rename computer` on Android, trim surrounding whitespace as on the web.
  Enable `Save` only for 1–120 Unicode code points that differ from the
  trimmed saved name. Show `Enter a name.`, `Name is too long.` or
  `Couldn’t save. Your changes are kept.` inline and retain newer edits. The
  iOS native alert uses `Rename device` and `Device name`.
- `Delete computer` opens `Delete <name>?` with
  `This permanently deletes the computer and all its connections.` and
  destructive `Delete`. The native
  iOS alert uses `This permanently deletes the device and all its connections.`
  and `Delete device`. Keep errors visible and retryable. On success return
  to the catalog or wide placeholder.
- On Android, a confirmed rename updates the saved name. Deleting a computer
  or unlinking this phone removes its saved name on confirmation. Keep other
  saved names available when reopening while sync is pending or fails. A saved
  name alone never enables a session or management action.

## Verification

- Compare saved and refreshed cards, including status space and which actions
  are available. Check sorting, presence, search and empty results for owned
  and shared devices.
- Confirm setup detects additional computers without granting access.
- Check independent cloud and device failures, busy and unlimited capacity, and
  active chat navigation.
- Check offline session entry, mode availability and usage recovery.
- Check duration confirmation and rejection, immediate revocation and matching
  access states in the list and detail during sync, failure and recovery.
- Verify eligible members stay selected on refresh and only wider sharing needs
  reverification. Check owner updates, failed edits, deletion and access loss.
- Check illustrations, stacked actions, focus and Back in narrow and wide
  panes, large type, RTL and both themes.

# App updates

Home, Settings, update detail and required update share one check,
download and installation state. A started download can continue
after navigation or closing detail. Show the last confirmed versions
and reuse verified installation packages when eligible.

## Check timing

- On first visible window, check immediately if the installed version
  has never been checked. Otherwise use the shared due time. After a
  successful round, the next check is due ten minutes after success.
  While any app window remains visible, check on its due time. Apply
  this to fullscreen, split-screen and desktop windows, including
  visible windows without focus.
- With no visible app window, suspend new scheduled rounds and keep
  the existing deadline. A started round can complete or retry.
  At the next visible transition, run one overdue round or wait the
  remaining time. Reuse an active round. Rotation, focus, recreation
  and opening or leaving detail share process state and deadline.
- After a final failure, the next automatic round starts at least
  ten minutes after the round ended, or later if a valid
  `Retry-After` requires it. Preserve last confirmed version and
  visible failure while waiting. In-round retry uses the bounded budget.
- Opening detail shows the current check state. With neither a known
  update nor a result show the installed version and Check for Updates.
  On version change use the newly installed version's own check state.
  A confirmed compatibility floor immediately opens required update.

## Entry and presentation

In the [Home toolbar](inbox.md#home-toolbar) use the first of two fixed
48dp-wide slots with 4dp action gap. When an update is known use an
adapted Material 3 `FilledIconButton` with its default
`Primary` / `OnPrimary`, disabled colors and state feedback. Its
container and target fill the slot and match the search field height.
Use 48 × 48dp at default scale, fixed width and growing height
at large scale, 12dp radius and 24dp glyph. Use `download` for a
downloadable update and `update` for install stages or system
incompatibility. Use localized, weight-700 tabular 12sp percent during
download, with scaled visual size capped at 16dp. Announce phase and
action. Clip hover and ripple to the visible shape. Keep the search width
and second action slot stable as Settings switches to More.

The Settings row uses the shared geometry and 20dp `update` icon.
Its 14/20sp supporting state uses the same slot. For group width
at most 17 base-font units, place it below the title. Allow ellipsis
with complete accessible status. Use an 8dp theme dot with 6dp gap
for a new version. Checking or failure takes precedence over the
known update status. At unknown check status with no known update,
show the entry without a result.

### Detail panel

Use the shared adaptive panel (`SettingsSheet`) titled `App updates` with
`titleLarge` (22/28sp) title, 16dp side padding, 22dp bottom padding (12dp
in short windows below 480dp), and `bodyMedium` (14/20sp) version, size,
state and error text. Put installed version first. Place the shared result
area 8dp down and reserve two 20sp lines with 4dp gap. Put known target
version and size on the first row with 16dp between them (12dp in short
windows), wrapping with 4dp vertical gap. Put status or failure below.
Retain the result area during checking and downloading. Use `Unknown` for
absent package size and preserve it across later steps. Wrap large text and
make the body scroll when necessary.

Keep Close and the main action in a pinned bottom group, 16dp from results
(12dp in short windows below 480dp) with 8dp gap. Close minimum width is
72dp, primary uses the remainder. Minimum action height is 48dp and grows
with 20sp line height and 8dp top/bottom padding. Announce status changes
and preserve scroll and active focus. Use default panel transitions and
replace progress, outcome and recovery in place.

In short windows below 480dp (the shared short-window threshold), hide the
bottom-sheet drag handle (using 12dp top padding on phone), use 12dp bottom
padding and 12dp above actions, and condense version and size while
retaining units and the full accessible package size label. Keep title and
pinned bottom actions fixed whenever one line of body text fits between
them; when available height cannot hold the fixed title, one body line, and
pinned actions simultaneously, fold the title into the top of the
scrollable body while keeping Close and the main action pinned. Make the
body keyboard-focusable with 2dp focus styling and `PageUp`/`PageDown`
scrolling when overflowing. Close or system Back dismisses detail.

### Action and progress appearance

Use a native filled Material 3 `Button` for the primary action with
its pill shape, `labelLarge`, `Primary` / `OnPrimary` and enabled or
disabled feedback. The in-place preparing or downloading treatment retains
that frame with [`OnSurface` text on `SurfaceContainerHigh`](../shared/components.md#color-exceptions).
Before byte progress it shows only preparation text. With confirmed
byte progress show tabular percent and 2dp bottom progress line,
`Primary` fill on `SecondaryContainer`. Use a neutral 2dp inset
focus outline for in-place progress. Status text uses 14/20sp
`bodyMedium`, with `OnSurfaceVariant` for check and download
failures and `Error` for incompatibility and install failure.
Retain a confirmed Android requirement independently of check
errors.

## Check and download states

| Phase                                                | Home and Settings                                                                                                                                             | Update detail                                                                                                                                                                                 |
| ---------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Initial, no result or known update                   | Normal Home Filter and Settings, Settings entry without status                                                                                                | Installed version, `Check for updates`                                                                                                                                                        |
| Checking                                             | Settings `Checking…`, retain confirmed version state                                                                                                          | Installed version and in-place `Checking…`. Reopening joins the same round.                                                                                                                   |
| No update confirmed                                  | Settings `Up to date`                                                                                                                                         | Installed version and `You are up to date`                                                                                                                                                    |
| Check failed                                         | Settings `Check failed`                                                                                                                                       | Last confirmed version and failure reason, `Retry check` in main action                                                                                                                       |
| Compatible update available                          | `Download update` button starts download. Settings dot and `New version`                                                                                      | Installed and target versions and size, `Download update`                                                                                                                                     |
| Higher Android required                              | Update opens detail. Other tasks remain available while current app is supported.                                                                             | Keep versions and explain `This update requires a newer version of Android.`. Offer `Check versions` or failed-check `Retry check`. Use compatible confirmed targets for download or install. |
| Preparing and downloading                            | Immediately show localized 0% on tap, even before first byte. Show actual percent in place when received. Tap opens detail. Settings still shows new version. | `Preparing…` in action until byte progress, then `Downloading` with percent. Retain version and size.                                                                                         |
| Download failed or interrupted                       | Download icon opens detail. Settings still shows new version.                                                                                                 | `Download failed` or `The download was interrupted.` and `Retry download`. Keep version and size.                                                                                             |
| Verified package, waiting for install                | Update icon with `Waiting to install` semantics                                                                                                               | `Waiting to install` until Android handoff can proceed automatically.                                                                                                                         |
| User deferred, denied source permission or cancelled | Update icon continues install                                                                                                                                 | `Continue installation`, with verified package retained                                                                                                                                       |
| Install failed                                       | Update icon opens continuation                                                                                                                                | `Android couldn’t install the update.`. Use `Continue installation` if package remains valid, otherwise clear corrupt package and explain in download area.                                   |

`Retry check` and `Retry download` are immediate manual attempts from the
original action. Automatic wait times apply only to automatic
attempts. A tap during scheduled backoff takes over that next
attempt and cancels its timer. Exhaustion ends the round and the
button can start a new one. Prevent concurrent attempts of the
same operation. Reopening keeps failure and retry schedule.
Retry download for that same target version. Progress and retry
reuse the same geometry and current focus, including Close when
already focused. Installation continuation uses its separate action.

## Required update and installation

When confirmed unsupported, show the full-screen required entry
with the shared brand, width and system insets. Pin heading and
bottom main action and let explanation, versions and failures
scroll. Use the shared progress/action treatment, full content
width, 8dp vertical and 16dp horizontal padding and at least 48dp
touch height. Align bottom action to content, 24dp above safe
bottom or 12dp in short height. At below 13 base-font units use
the short title. Keep focus and actionable status on changes.

If compatibility requires a newer Android system, explain the
confirmed system requirement in the same page. Preserve versions
and size. Download and install need a target that meets both
minimum supported version and device compatibility. With no
confirmed target, check and use `Check versions`. Show
`A suitable update is not available yet.` when appropriate and place check failure in
the body. Retain the fixed action in each state.

After one download tap and package validation, hand off automatically
to the Android installer while foregrounded. If validation completes
in background, continue when Okou returns to foreground. Use direct
install, system confirmation, or install-source permission as
required by Android. The in-app explanation uses the shared
confirmation dialog with `Later` and `Open Settings`. On granting permission,
continue the same pending installation. System screens own their UI.

After cancellation, permission denial or install failure, return
to the origin with the verified package and `Continue installation`. Return to
the required page if required. Keep draft, searches, forms and
reading position. Verify downloaded package during restart and
clean up old APKs on first start after upgrade. Show installed
version and restore the interrupted task. At the root use Android's
Back behavior.

## Acceptance scenarios

- With a first-visible unexamined version, check immediately. Resume
  four minutes after success and wait the remaining six. Verify a
  continuously visible, unfocused desktop window checks at ten
  minutes. Rotate, rebuild, and reopen detail without a second round.
- Hide all windows across multiple intervals and resume for one
  check. Repeat with a round already in flight. Exhaust retries,
  check ten-minute or later provider timing, and use manual check
  or download during and after a delay.
- Verify toolbar layout and labels with no update, available update,
  immediate 0%, real progress, failed download and ready install.
  Inspect long status in light and dark, 200% text and short windows.
- Verify the optional and required incompatible flows, installation
  source dialog, authorization, defer, failed install, and continuation
  from a verified APK. Complete an install and verify restoration,
  cleanup, and the new version's own check state.

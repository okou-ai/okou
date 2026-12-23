# App updates

Home, Settings, update detail, and required update share one check, download,
and installation state. Started downloads continue across navigation or panel
dismissal; verified packages are reused when eligible.

## Check timing

- On first visible window for an unchecked installed version, check
  immediately. Otherwise check when due—ten minutes after the previous
  successful round (or after a final failure, respecting any longer
  `Retry-After`), running automatically while any app window stays visible
  (including unfocused split-screen or desktop windows).
- Suspend new scheduled rounds while no app window is visible (retaining the
  due time and letting an in-flight round finish); run one overdue round on
  next visibility. Rotation, recreation, and detail navigation share the same
  active round and deadline.
- A confirmed compatibility floor or HTTP 426 opens Required update immediately,
  even while restoring the saved decision or verifying a cached APK. Save the
  strongest known minimum for this installed version as soon as the record is
  loaded. Only offer a recovered APK if it still meets that minimum and passes
  verification.

## Entry and presentation

- **Inbox header:** When an update is known, its button stands at the end of
  the Inbox header, `8dp` before the list menu, so the menu keeps its place.
  Render a neutral [floating control](../shared/components.md#floating-controls)
  (`48dp` wide and as tall as the header's controls) with an `OnSurface` glyph and
  the unread dot on it while the update waits for the reader. It stays quiet:
  amber is the `Install` commit in the sheet. Show a `20dp`
  `download` when downloadable or `update` for install
  stages/incompatibility; during download show tabular `12sp` Bold localized
  percent capped at `16dp` per
  [typography exceptions](../shared/foundations.md#registered-typography-exceptions).
  Without an action the glyph dims and the dot leaves; the keyboard focus ring is
  the floating controls' own.
- **Settings row:** Standard `On this device` row (`20dp` `update` icon,
  `bodyMedium` supporting status stacking at narrow/large text, the `8dp`
  unread dot in `running` sky (amber is kept for a commit) `6dp` before
  `New version`; checking or failure takes precedence over
  known update; omit status when never checked and no update is known).

### Detail panel

Uses the [shared adaptive panel](../shared/components.md#menus-panels-and-confirmation-dialogs)
titled `App updates`. One grouped card lists the facts, a row each (label
leading, value trailing in tabular figures): `Installed`, then `Available` and
`Size` once an update is known. The status or error line stands `8dp` below the
card on its rows' text edge, with one line always kept for it. The pinned actions
are the shared form actions: `Close` and the update action at their natural
widths at the trailing edge, `8dp` apart, `>= 48dp` tall. The action takes the room
of its longest label, so it keeps its place from one state to the next. Facts that
arrive grow the sheet upwards from its actions. The body scrolls, with
`PageUp`/`PageDown` in short windows.

### Action and progress appearance

Download, `Retry download`, and install use a pill filled primary `Button`;
`Check for updates`, `Retry check`, and `Check versions` are outlined (checking
is not a commit). While it works—checking, preparing, downloading, installing, or
waiting to install—the action has one look: the same frame with the
`FloatingControl` fill and edge and `OnSurface` text
([color exceptions](../shared/foundations.md#color-exceptions)). A download shows
`Preparing…` until byte progress arrives, then tabular percent plus a `2dp`
bottom progress line (`running` sky fill, the working colour, on
`SecondaryContainer`, `2dp` inset focus outline). Use `OnSurfaceVariant` for check/download errors and `Error`
for Android incompatibility and install errors.

## Check and download states

| Phase                                            | Home and Settings                                                            | Update detail                                                                                                  |
| ------------------------------------------------ | ---------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------- |
| Initial (no result or update)                    | Normal Home Filter + Settings; Settings row without status                   | Installed version, `Check for updates`                                                                         |
| Checking                                         | Settings `Checking…` (retain confirmed version state)                        | Installed version, in-place `Checking…`                                                                        |
| Up to date                                       | Settings `Up to date`                                                        | Installed version, `You are up to date`                                                                        |
| Check failed                                     | Settings `Check failed`                                                      | Last confirmed version, failure reason, `Retry check`                                                          |
| Compatible update available                      | `Download update` toolbar button; Settings dot + `New version`               | Installed + target version & size, `Download update`                                                           |
| Higher Android required                          | Update opens detail; rest of app stays usable while supported                | Versions + `This update requires a newer version of Android.` (`Error`); `Check versions` / `Retry check`      |
| Preparing & downloading                          | Toolbar shows immediate `0%` then live percent; Settings keeps `New version` | `Preparing…` then `Downloading · <percent>` + `2dp` bottom bar                                                 |
| Download failed or interrupted                   | Download icon opens detail; Settings keeps `New version`                     | `The download didn’t finish.` or `The download was interrupted.`, `Retry download`                             |
| Could not save the update                        | Download icon opens detail; Settings keeps `New version`                     | `Couldn’t save the update.` (`Error`), `Retry download`                                                        |
| Verified package, waiting for install            | Update icon (`Waiting to install`)                                           | `Waiting to install` until foreground handoff proceeds                                                         |
| Deferred, install permission denied, or canceled | Update icon continues install                                                | `Continue installation` (retaining verified package)                                                           |
| Install failed                                   | Update icon opens continuation                                               | `Android couldn’t install the update.` (`Error`); `Continue installation` if valid, else clear corrupt package |

`Retry check` and `Retry download` run immediately (superseding scheduled
backoff while preventing concurrent attempts) and preserve focus in place.
If the device cannot save the update, show the error immediately and wait
for a manual retry. Keep the eligible version and any required update in place.

## Required update and installation

When the installed version falls below the minimum supported floor, display the
[full-screen entry screen](../shared/layout-and-navigation.md#full-screen-entry-screens)
with its one action pinned full width (`52dp`) at the bottom. Heading,
explanation, the facts card (`Installed`, `Available`, `Size`) and the status line
start under the brand, left-aligned, and scroll together, so what arrives later
never moves what is being read. If compatibility
requires a newer Android release or no suitable target exists, explain clearly
(`A suitable update is not available yet.`) with `Check versions`.

Once a download verifies, continue installation automatically in the foreground
or on the next foreground return, even after the user closes the panel. Explain
missing install-source permission in the shared confirmation dialog
(`Later` / `Open Settings`) and continue automatically once granted. On Android 12
and later, eligible updates can install without a second prompt. If Android
requires confirmation, show its prompt once when the app is in the foreground.
If the prompt disappears before Android reports a result, keep
`Continue installation` available to reopen that same request. Returning to
the app or rotating the device must not open the prompt again automatically.

Cancellation, denial, or failure returns to the user's prior task with
`Continue installation` available. If Android evicted the package, offer a
download when revalidation finds it missing.

After a successful in-app update, Okou tries to reopen once in the Android
profile that started the update, just as if the user tapped the app icon.
Other profiles and external updates stay closed. Users can open Okou manually
if Android blocks the launch or if the previous build did not request a return.
On first start after upgrade, clean up old APKs, show the new installed
version, and start fresh check state.

## Verification

- Verify 10-minute check cadence across visible/hidden windows, `Retry-After`
  handling, and manual `Retry check` / `Retry download` takeover.
- Verify the Inbox header stays stable across no-update, immediate `0%`, live
  percent, failed download, and ready-to-install states, as a neutral
  control with its dot in light and dark themes.
- Verify automatic installation after returning to the app, both with and
  without system confirmation. Dismiss the prompt without a result, rotate,
  and explicitly continue. Only one installation session should be submitted.
- Install Okou in personal and work profiles. Check that a successful in-app
  update requests a single return in the initiating profile only. Verify manual
  launch after a system block and no automatic return after an external update.
- Verify optional vs. required incompatible flows, install-source permission
  confirmation, continuation from a verified APK, and compact `< 480dp` +
  `200%` font layout in light and dark themes.

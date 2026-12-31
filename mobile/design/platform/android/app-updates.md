# App updates

Use the installed distribution for Android update checks, download and
installation.
[Required updates](../../features/workspace.md#required-updates)
override ordinary offers, including a download already in progress.

## Entry and presentation

- Keep the account avatar and Settings entry in their usual
  [Inbox bottom bar](../../features/inbox.md#bottom-bar) position. For 24 hours
  after the device installs an update, hide the avatar dot and its
  `New version` accessibility state. Only another installed update restarts
  this interval. First installs, checks and downloads do not start it.
  When it ends, show both indicators if an update is still available, even
  if the inbox stayed open. Do not move controls when the status changes.
- Under **On this device**, show `App updates` with the `refresh-cw` icon and
  `Current version: <version>` as supporting text. Reserve space for status,
  stacked on narrow screens and at large font scales. Allow two lines for a
  status next to the version. Indicate a new version with a dot even while the
  avatar dot is hidden. Opening the row never leaves Okou.
- Both Android channels use the
  [shared adaptive panel](../../shared/components.md#menus-panels-and-confirmation-dialogs)
  with an `App updates` heading, installed version, result and pinned actions.
  In one grouped card show Installed, plus Available and Size when known. Keep
  space for the status below the card. Use the shared form actions, reserving
  the longest label so the buttons stay put. Support keyboard reading in short
  windows. Restore focus to the row after dismissal and retain it when progress
  replaces a focused action or vice versa, following the
  [current input mode](../../shared/components.md#press-hover-focus-and-selection).
- Offer only confirmed information. For the website APK include target version
  and package size when available. Google Play determines availability for the
  current account and device. Do not infer a version name or size from the
  website release or the Play build number.

### Action and progress appearance

Use the primary treatment for download and install, and the secondary tonal
treatment for checks. Replace the action in place while it works. Use tabular
progress on a `FloatingControl` fill with an `OnSurface` label plus a `2dp`
bottom `Running` progress bar on `SecondaryContainer`.
Show transferred size, total and a fraction only with a known positive total.
Keep an indeterminate state while waiting. Never start another download from a
progress indicator.

## Check and download states

- Keep the installed version visible during checks. On failure offer
  `Retry check`. An unknown result cannot establish that the app is up to date.
- Show progress both in Settings and in the open panel. Closing the panel keeps
  the transfer running. On failure replace progress with a recovery action. For
  a definitive result after dismissal, use the originating pane's
  [Snackbar](../../shared/state-and-feedback.md#floating-feedback-and-undo).
  Offer installation directly for a verified download. Keep the result
  accessible in Settings after the message disappears. If installation fails,
  show the failure on the row even if the package remains available. If a
  package disappears before installation, offer another download and report the
  failure even when installation started from the Snackbar.
- For ordinary updates, let the user decide when to install a downloaded update.
  Canceling platform confirmation is a normal return. Do not reopen it
  automatically or report cancellation as a failure.

## Google Play

Check on opening the panel. Restore active transfers and downloaded updates on
return. `Update` asks for Play confirmation. Use a flexible download for
ordinary updates and offer `Install and restart` once ready. Prefer immediate
installation for a required update. If unavailable, keep the existing flexible
transfer and restart action on the blocking screen.

- Show waiting, transfer, installation, cancellation and failure consistently
  across open windows. Keep progress moving forward. Once installation starts,
  keep progress in place without a second restart action. Remove withdrawn
  offers.
- Keep the last confirmed indicator and any installation failure through
  unsuccessful automatic checks. Offer `Retry check` until a user check or a
  changed offer resolves the failure. Offer storage management only for
  confirmed insufficient storage.
- When Play requires the store or cannot open confirmation, keep
  `Open Google Play` available for that offer. Open the listing only on request
  and use
  [external link recovery](../../shared/layout-and-navigation.md#external-links).
  Store unavailability alone does not justify an update dot.
- Keep automatic discovery silent. If a Snackbar install cannot proceed, offer
  to return to recovery in Okou. Let blocked users check again when no release
  is available.

## Website APK and Debug

Check an unexamined installed version on first visibility, refreshing
periodically while visible while honoring server delays. Keep the last
confirmed offer through temporary failures. `Retry check` and `Retry download`
act immediately.

- Offer only verified, compatible packages that meet the required minimum.
  Offer a fresh download for a missing, incomplete or corrupt file. For a
  rejected package or unsupported Android version, offer `Retry check` for a
  suitable release. Keep rejection visible alongside check errors until each is
  resolved. Report save errors separately without assuming storage is full.
- Offer `Continue installation` for verified downloads. Start required
  installation when in the foreground. Explain install permission with `Later`
  and `Open Settings`, then continue once granted. Show the system prompt once
  per attempt. Allow explicit continuation after denial, cancellation or a lost
  prompt.

## Verification

- Check the dot, version, status and keyboard focus in both themes, short
  windows and large text.
- Check both channels during the first day after an update, at 24 hours and
  on return from the background. Verify that Settings still shows the offer.
- Dismiss the panel during download. Check progress, completion and recovery in
  Settings and across windows.
- Confirm Play consent, cancellation, restart, withdrawn offers and store
  handoff.
- Check recovery for a rejected or missing package, an interrupted installation
  and denied permission.
- Confirm a blocked installation stays blocked with a way forward after
  restart, cancellation or an unavailable release.

# App updates

In-app update checking, downloading, Google Play flexible and immediate updates,
website APK polling/verification/installation, the Settings `App updates` row,
and the Inbox account avatar update dot are **Android-only**. iOS distributes
updates through the App Store and TestFlight (exposing only the read-only
`Version` row under Support in [Settings](../../features/settings.md#settings-layout))
and shares only the full-screen blocking required-update gate
described under [Check and download states](#check-and-download-states).

## Entry and presentation

- Keep the list menu and Settings in their usual
  [Inbox](../../features/inbox.md#home-toolbar) positions. The unread dot on the
  account avatar and an accessible state description indicate an available
  update. Do not move controls when the status changes.
- Under **On this device**, show `App updates` with the `refresh-cw` icon and
  `Current version: <version>` as supporting text. Reserve space for status,
  stacked on narrow screens and at large font scales. Allow two lines for a
  status next to the version. Indicate a new version with a dot. Opening the row
  never leaves Okou.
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
progress and
the [registered progress treatment](../../shared/foundations.md#color-exceptions).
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
- A required update (including a server upgrade-required response) replaces the
  workspace with a blocking full-screen view that cannot be dismissed. Returning
  from a store or canceling does not lift the block:
  - **Android:** Uses the
    [full-screen entry screen](../../shared/layout-and-navigation.md#full-screen-entry-screens)
    layout (with wordmark), showing `"Update Okou to continue"` over `"This
    version is no longer supported. Update to keep working."`, keeping the
    installed version, reason, channel update/download flow, and retry action
    available. While blocked, cancel push registration and notification
    reconciliation. Returning to the foreground leaves both suspended.
  - **iOS:** Covers the workspace with a non-dismissible centered empty-state
    view (no wordmark) showing Lucide `download` on the `52pt` mark circle,
    `"Update required"`, and `"This build no longer supports the current API.
    Install the latest Okou build to continue."`, with a primary action matching
    the detected installation channel (`Open App Store`, `Open TestFlight`, or
    `Try again` if distribution could not be determined).

## Google Play

Check through Google Play on opening the panel. Recover in-progress work and
downloaded updates on foreground return. A tap on `Update` starts the Play
confirmation when permitted. Use flexible updates for ordinary downloads and
`Install and restart` after successful download. For a required update, prefer
an immediate update and resume it when Play permits. If a flexible download is
already running and Play cannot start an immediate update, keep its progress and
the eventual restart action on the required screen. Keep the required decision
for the installed version across restarts.

- Distinguish waiting for Play from a failed download. Recheck availability
  before a new attempt. When Play withdraws an update, clear its progress and
  restart action. Show them again only when Play confirms an active update,
  including one started in another window. Keep progress moving forward when
  notifications arrive out of order. A newly opened window shows the latest
  progress, completion, failure or cancellation even when the download changes
  during its first check. If another window finishes or cancels a download while
  Play checks a tap on `Update`, show the result without reopening confirmation.
- Install only when Play confirms the download is still ready. While Play
  processes a restart, keep installation progress visible across foreground
  returns, window recreation and a switch to the required screen. Late download
  notifications must never offer a second restart or hide an installation
  failure. Keep listening during recreation so a failed download or installation
  still offers recovery and cancellation returns quietly.
- Returning to the foreground with the same offer does not clear an installation
  failure. Keep `Retry check` available until the user checks again or Play
  reports a new operation, a different version or no available update. A failed
  automatic check preserves the confirmed update indicator, transfer progress
  and any unresolved installation failure. Finding the same offer on a later
  check still leaves the failure visible. Offer storage management only when
  Play identifies insufficient storage.
- When Play requires the store, in-app updates are unavailable or Android cannot
  launch Play confirmation, offer `Open Google Play`. After a launch failure,
  keep that action when returning to the same offer or reopening the panel,
  including when the result arrives before the first version check after
  activity recreation. Open the listing only on user action, following
  [external link failures](../../shared/layout-and-navigation.md#external-links).
  Keep the update indicator when Play confirms an offer but requires the store.
  An unavailable store alone does not establish that an update exists. If Play
  cannot recheck an update when the user chooses to install it from the
  Snackbar, offer to open the recovery action in Okou. Keep routine discovery
  silent. If no release is available for a blocked device, allow another check
  without repeatedly sending the user to the store.

## Website APK and Debug

### Check timing

- On first visible window for an unchecked installed version, check immediately.
  Otherwise check when due—ten minutes after the previous successful round (or
  after a final failure, respecting any longer `Retry-After`), running
  automatically while any app window stays visible (including unfocused
  split-screen or desktop windows).
- Suspend new scheduled rounds while no app window is visible (retaining the
  due time and letting an in-flight round finish); run one overdue round on next
  visibility. Rotation, recreation, and detail navigation share the same active
  round and deadline.
- A confirmed compatibility floor or server required-update response opens
  Required update immediately, even while restoring the saved decision or
  verifying a cached APK. Save the strongest known minimum for this installed
  version as soon as the record is loaded. Only offer a recovered APK if it
  still meets that minimum and passes verification.

### Verification and installation

Keep background retries for transient network errors. `Retry check` and
`Retry download` take over pending backoff immediately. Preserve the last
confirmed release. Report saving failures without assuming storage is full.
Clear the update record error as soon as the current record is saved, even
when the release is unchanged. Saving the record leaves any outstanding
download, verification or installation error and its retry action in place.
Discard incomplete or corrupt downloads and download again. Never install a
mismatched package. After an identity mismatch, show `Retry check` and keep the
rejected package unavailable for download. Show checking progress until the
request finishes. A package rejection and a failed release check can occur in
either order. Show both in the panel or required screen until each is resolved.
A successful check for the same package clears only the check error. If this
device needs a newer Android version, offer a check for compatible releases.

Keep verified packages for `Continue installation`. For a required download,
begin the handoff when in the foreground. Explain missing install-source
permission in the shared confirmation dialog (`Later` / `Open Settings`).
Continue once granted. If Android needs confirmation, launch it only once per
request. Allow explicit continuation after denial, cancellation or a lost
prompt. Revalidate the file before installation, and offer a download when the
file is missing.

## Verification

- On Android: check stable Home actions, Settings, status changes, focus and
  pinned controls in narrow and short windows, 200% text and both themes.
- On Android: check interrupted downloads, dismissal, permission, retries, file
  validation, installation and cancellation across navigation and recreation.
- On Android: open another window during a Play download. Verify completion,
  failure and cancellation there without having to leave and return.
- On Android: verify Play eligibility, consent, download, restart, store
  failures and required updates on a Play test track. Confirm both channels keep
  the required gate while an eligible release is unavailable.
- On iOS: verify that a server upgrade-required response presents the
  non-dismissible `Update required` screen with the distribution-matched action
  (`Open App Store`, `Open TestFlight`, or `Try again`) and does not lift the
  block on return from the store.

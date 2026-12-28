# Notifications

## Settings entry and permission timing

The `Notifications` row (`bell`) in [Settings](settings.md#settings-layout)
reports system status. Ask automatically at most once, immediately after the
first accepted message send on a push-capable device. Cold launch, a rejected
send or unavailable push never prompts. Refresh permission and delivery status
on foreground return.

- **Android** shows `On` when notifications and the chat-run channel are
  enabled, `Off` when disabled, or `Unavailable` without the required services
  or configuration. Disable the unavailable row, omit its chevron and show
  `Push notifications require Google Play services.` On tap request permission
  when allowed, otherwise open notification settings or app details.
- **iOS** shows `Turn on` to request permission, `On` to open app settings or
  `Off in Settings` to open notification settings after denial. If registration
  fails add `Retry notification setup` (`bell-ring`) immediately below.

## Notification appearance

Identify the completed or failed chat run. Suppress redundant notifications
while viewing its workspace in the foreground. Alert normally for another
workspace of the same signed-in account.

Android uses the monochrome Okou mark and
[brand accent](../shared/foundations.md#color-exceptions) on the `Chat runs`
channel. The system controls final tint. iOS uses the app icon, native banner,
sound and badge.

## Tap routing and tray sync

After sign-in and workspace access are confirmed, open the matching workspace
and chat at the target run, including on cold launch and for newly created
chats. Ignore wrong-account taps. Respect later navigation and explicit
workspace choices. Receiving an alert alone never navigates.

- **Android** dismisses overlays, highlights the run briefly and returns to
  that workspace’s list on Back. Keep the chat open with
  `This message is unavailable.` only if complete history confirms a missing
  run. Return to Inbox with load feedback if the list fails.
- On a failed Android workspace switch show one
  [Snackbar](../shared/state-and-feedback.md#floating-feedback-and-undo) on the
  active surface. Prefer the conversation or draft over the list and a covering
  viewer over its panel. Keep the composer clear and other panes undisturbed.
  Use session feedback only at the initial chooser.
- **iOS** shows `Unable to update account` on switch failure or
  `Unable to open chat` with
  `This chat is no longer available in this workspace.` for a missing chat.

Keep delivered notifications in sync with reads, mutes, archives, deletions and
remote changes on return and while active. Clear the previous account’s
notifications on sign-out or switch. On iOS clear the badge immediately on
foreground entry and keep acknowledged counts cleared.

## Verification

- Check first-send timing, denial, system settings return and unavailable push.
- Check registration recovery and accessible row status at large text sizes.
- Compare foreground alerts for the active and another authorized workspace.
- Open a new or missing chat and a missing run from cold and warm launches.
- Check tray and badge clearing after reading, sign-out and account changes.

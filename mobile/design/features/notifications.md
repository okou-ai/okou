# Notifications

## Settings entry and permission timing

Both Android and iOS expose a single `Notifications` status row in
[Settings](settings.md#settings-layout) rather than a custom in-app notification
toggle switch, delegating OS-level permission and channel/alert control to
system settings once prompted. Returning to the foreground refreshes the status
and reconciles push registration automatically.

Request OS notification permission automatically **at most once**, immediately
after the user's first accepted message send on push-capable devices—never on
cold launch, rejected sends, or devices where push is unavailable.

### Platform differences (Settings entry and permission timing)

- **Android:**
  - Placed under `On this device` above `App updates` with a `20dp`
    `notifications` icon showing one localized value:
    - `On` when push delivery is supported and OS notifications plus the
      chat-run notification channel are enabled;
    - `Off` when push is supported and permission or notifications are disabled;
    - `Unavailable` on devices without Google Play services or push
      configuration (row disabled, trailing chevron omitted, supporting text
      `Push notifications require Google Play services.`).
  - Do not add inline error banners or custom switches in Settings. Tapping when
    available requests Android 13+ notification permission if not yet prompted
    or rationale-eligible; otherwise opens Android's app notification settings
    (falling back to app details settings).
- **iOS:**
  - Placed under `Preferences` with a `20pt` `bell` icon (with the section
    footer `"Notifications tell you when a chat finishes. Choose connectors
    under + in the message composer."`) showing:
    - `On` when authorized (tapping opens iOS app Settings);
    - `Off in Settings` when denied (tapping opens iOS notification settings);
    - `Turn on` when authorization has not yet been determined (tapping triggers
      the system permission prompt).
  - If APNs registration fails, show a conditional `Retry notification setup`
    row (`bell-ring` icon) directly below `Notifications`.

## Notification appearance

Run completion and failure alerts identify the finished or failed chat run and
suppress redundant banners while the user is already viewing the notification's
active workspace in the foreground (still alerting for notifications belonging
to another workspace of the same account).

### Platform differences (Notification appearance)

- **Android:** Uses the monochrome Okou mark as the small icon and brand orange
  (`#FFA500`) as the system notification accent on the `Chat runs` FCM channel
  (Android owns final tinting per system surface). Skips posting to the tray
  while the target workspace is in the foreground.
- **iOS:** Uses APNs with the standard iOS app icon and native alert, sound, and
  badge presentation. A Notification Service Extension and background push
  handler prefetch the target thread within a bounded `25s` window before
  display or open. Foreground presentation returns no banner/sound for the
  active workspace and native banner + sound for another workspace of the same
  signed-in account.

## Tap routing and tray sync

Tapping a run completion or failure notification routes to the matching
authenticated account and workspace (automatically switching workspaces if
needed, including during cold-start startup), opens the target chat (resolving
newly created chats via list sync when uncached), and anchors to the target run.

- **Active tray reconciliation:** Reconcile delivered OS notifications against
  server state on foreground resume, local read/mute/archive/delete
  confirmations, and realtime updates. Clear prior-account notifications
  immediately on sign-out or account switch, and remove only notifications
  belonging to the reconciled session.

### Platform differences (Tap routing and tray sync)

- **Android:**
  - Dismisses open overlays and sheets, scrolls to and briefly highlights the
    target run, and returns to that workspace's list on Back.
  - Ordinary user navigation cancels only a pending route for the current
    workspace; an explicit workspace switch takes precedence over an automatic
    notification switch.
  - **Failure feedback:** If automatic workspace switching fails, show one
    [error Snackbar](../shared/state-and-feedback.md#floating-feedback-and-undo)
    in the active pane. Give an open conversation or draft precedence over the
    adjacent list. Keep the composer clear and leave the other pane's feedback
    alone. When a full-screen attachment viewer covers Mail review or a reply
    fork, show the error in the viewer and retire it when the viewer closes. If
    workspace access is confirmed while the same page or panel stays open, keep
    the message and its remaining display time. Use the session Snackbar only on
    the initial workspace chooser. If the chat list read fails, return to Inbox
    with its load-failure Snackbar. If the target run is absent from confirmed
    history, keep the chat open with `This message is unavailable.` Keep
    cancelled, superseded, or incomplete-history taps silent.
- **iOS:**
  - Waits for identity/membership startup before resolving the pending tap
    (never routing from background prefetch), discards taps belonging to a
    different user, and cancels superseded navigation requests.
  - **Failure feedback:** Shows an `"Unable to update account"` alert if
    automatic workspace switching fails, and an `"Unable to open chat"` alert
    (`"This chat is no longer available in this workspace."`) if the target
    thread cannot be opened.
  - **Badge clearing:** Entering the foreground clears the app badge to `0`
    immediately under a monotonic per-account sequence number so in-flight or
    older server reconciliation responses never restore an already-acknowledged
    badge count.

## Verification

- Verify first-send automatic permission timing on both Android and iOS (at most
  once immediately after the first accepted send; never on cold launch or
  rejected sends) and foreground refresh after toggling OS notification
  settings.
- Verify cold-start and warm notification taps across same-workspace,
  cross-workspace, newly created, and missing-chat/missing-run targets, plus
  active tray clearing on read/mute/archive/delete, realtime sync, and
  sign-out/account switch.
- On Android: verify `On`, `Off`, and disabled `Unavailable` states, monochrome
  mark + `#FFA500` accent, overlay/Share-mode dismissal, run highlight, and
  pane-scoped failure Snackbars.
- On iOS: verify `On`, `Off in Settings`, `Turn on`, conditional `Retry
  notification setup`, foreground suppression for active vs. other workspace,
  monotonic foreground badge clearing, and failure alerts.

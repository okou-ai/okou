# Notifications

## Settings entry and permission timing

Under `On this device` in [Settings](settings.md#settings-layout) (above
`App updates`), show a single `Notifications` row (`20dp` `notifications` icon)
displaying one localized value:

- `On` when push delivery is supported and OS notifications plus the chat-run
  notification channel are enabled;
- `Off` when push is supported and permission or notifications are disabled;
- `Unavailable` on devices without Google Play services or push configuration
  (row disabled, trailing chevron omitted, supporting text `Push notifications
  require Google Play services.`).

Do not add inline error banners or custom switches in Settings. Tapping when
available requests Android 13+ notification permission if not yet prompted or
rationale-eligible; otherwise opens Android's app notification settings
(falling back to app details settings). Returning to the foreground refreshes
the status and reconciles push registration automatically.

Request Android 13+ notification permission automatically **at most once**
immediately after the user's first accepted message send on push-capable
devices—never on cold launch, rejected sends, or devices where push is
unavailable.

## Notification appearance

Run completion and failure notifications use the monochrome Okou mark as the
small icon and brand orange (`#FFA500`) as the system notification accent
(Android owns final tinting per system surface).

## Tap routing and tray sync

Tapping a run completion or failure notification routes to the matching
authenticated account and workspace (automatically switching workspaces if
needed, including during cold-start fast path before all memberships finish
loading), dismisses open overlays and sheets, opens the target chat (resolving
newly created chats via list sync when uncached), scrolls to and briefly
highlights the target run, and returns to that workspace's list on Back.

- Ordinary user navigation cancels only a pending route for the current
  workspace; an explicit workspace switch takes precedence over an automatic
  notification switch.
- **Failure feedback:** If automatic workspace switching fails, show one
  [error Snackbar](../../../mobile/design/shared/state-and-feedback.md#floating-feedback-and-undo) in the
  active pane. Give an open conversation or draft precedence over the adjacent
  list. Keep the composer clear and leave the other pane's feedback alone.
  When a full-screen attachment viewer covers Mail review or a reply fork,
  show the error in the viewer. Closing the viewer retires that error.
  If workspace access is confirmed while the same page or panel stays open,
  keep the message and its remaining display time.
  Use the session Snackbar only on the initial workspace chooser.
  If the chat list read fails, return to Inbox with its load-failure Snackbar.
  If the target run is absent from confirmed history, keep the chat open with
  `This message is unavailable.` Keep cancelled, superseded, or incomplete-history
  taps silent.
- **Active tray reconciliation:** Reconcile active status-bar notifications
  against server state on foreground resume, local read/mute/archive/delete
  confirmations, and realtime updates (clearing prior-account tray
  notifications immediately on sign-out or account switch, and removing only
  notifications belonging to the reconciled session).

## Verification

- Verify `On`, `Off`, and disabled `Unavailable` states, Android 13+ first-send
  permission timing (never on cold start), and settings round-trip refresh.
- Verify cold-start and warm notification taps across same-workspace,
  cross-workspace, newly created, and missing-run targets (including dismissal
  of open panels and Share mode).
- Verify active notification clearing on read/mute/archive/delete, realtime
  sync, and sign-out/account switch.

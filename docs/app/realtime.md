# Web connections and notification delivery

The Platform client delegates transport recovery to the Ably JavaScript SDK.
The SDK monitors browser connectivity, reconnects, renews credentials through
the supplied auth callback, reattaches channels and recovers messages when
continuity is available. The application owns the initial read, the subscription
lifetime and the response to each delivered message.

## When data changes

- **Startup.** Read the initial state independently of connection events.
  The shared sync frontier compares local cursors with the server at startup.
  Registering a subscription does not invalidate the snapshot.
- **Notification.** Handle the delivered topic and payload. Refresh only the
  resource affected by that change. A replayed message takes the same path
  as a live message.
- **Network changes.** Leave browser `online` and `offline` events to the SDK.
  An internet connection does not establish that a service is reachable.
  Neither reconnection nor channel attachment means a resource changed.
  Do not use those events, `resumed`, or a disconnect timer to refresh data,
  repeat the startup sync, or manufacture a notification.
- **Account or view changes.** Release listeners when their owner ends.
  Close the client when the member session ends. A view can refresh on a
  meaningful lifecycle transition, such as returning to a visible page.

Delivery has limits. Changes before subscription or outside the recovery
window can be missed. The last snapshot can remain visible until another
relevant message, an explicit refresh, or a new initial read. For an operation
that needs current data, read or validate the authoritative state when the
operation runs.

## Presence

Read the initial device membership and follow SDK membership notifications.
For foreground presence, use page visibility to enter and leave. Wait for
attachment before entering so the caller observes attachment failures.
The SDK restores existing membership. If the first attachment fails before
entry, a later visible-page transition can register the client. Do not add
a channel state listener to repeat entry.

## Enforcement and verification

Platform ESLint rejects browser connectivity listeners and handler properties.
The `lint:runtime-imports` check also scans Ably adapters for manual recovery
hooks and retry settings. Keep transport changes in the adapters. Other
transports, including device streams, have separate lifetimes.

Run `pnpm -F @okouai/app lint` from `turbo/`. In a page test, keep the
snapshot visible through attachment and reconnect, then deliver a relevant
message and verify that the view updates. Test SDK-specific behavior with
the real client and a simulated WebSocket server.

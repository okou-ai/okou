import AppKit
import notify

/// These notifications only invalidate cached state. A fresh check of both
/// grants is always required. The TCC notification is undocumented and can
/// be missed, so active hosts also have a revocation deadline.
@MainActor
public final class PermissionEvents {
  private var privacyToken: Int32 = -1
  private var observers: [NSObjectProtocol] = []
  public let observesPrivacy: Bool

  public init(_ changed: @escaping @MainActor @Sendable () -> Void) {
    var token: Int32 = -1
    let status = notify_register_dispatch(
      "com.apple.tcc.access.changed", &token, .main
    ) { _ in
      MainActor.assumeIsolated { changed() }
    }
    observesPrivacy = status == 0
    if observesPrivacy { privacyToken = token }

    let center = NSWorkspace.shared.notificationCenter
    for name in [
      NSWorkspace.didWakeNotification, NSWorkspace.sessionDidBecomeActiveNotification,
      NSWorkspace.sessionDidResignActiveNotification,
    ] {
      observers.append(
        center.addObserver(forName: name, object: nil, queue: .main) { _ in
          MainActor.assumeIsolated { changed() }
        })
    }
  }

  public func stop() {
    if privacyToken >= 0 {
      notify_cancel(privacyToken)
      privacyToken = -1
    }
    for observer in observers {
      NSWorkspace.shared.notificationCenter.removeObserver(observer)
    }
    observers.removeAll()
  }
}

import SwiftUI
import XCTest

@MainActor
func enclosingCell(_ view: UIView) -> UICollectionViewCell? {
  var ancestor = view.superview
  while let parent = ancestor {
    if let cell = parent as? UICollectionViewCell { return cell }
    ancestor = parent.superview
  }
  return nil
}

@MainActor
func unmount(_ window: UIWindow) {
  window.endEditing(true)
  window.isHidden = true
  window.rootViewController = nil
}

/// Waits until `predicate` holds. It is checked at the end of every main run-loop turn, where the
/// run loop sleeps or exits after Core Animation commits, and a timer wakes an idle run loop so
/// state that another thread publishes is checked too. The predicate only observes. A failure
/// reports the checks and the longest time the main thread ran without reaching one.
@MainActor
func eventually(
  timeout: Duration = .seconds(3), file: StaticString = #filePath, line: UInt = #line,
  message: @autoclosure () -> String = "",
  _ predicate: @escaping @MainActor () -> Bool
) async throws {
  try Task.checkCancellation()
  if predicate() { return }
  let turns = MainRunLoopTurns()
  let result: XCTWaiter.Result
  if timeout > .zero {
    let ready = XCTestExpectation(description: "Native readiness at \(file):\(line)")
    // Core Animation commits at order 2,000,000; a later check sees the committed layout.
    let check = CFRunLoopObserverCreateWithHandler(
      kCFAllocatorDefault, MainRunLoopTurns.activities.rawValue, true, CFIndex.max
    ) { observer, activity in
      MainActor.assumeIsolated {
        guard turns.observe(activity), predicate() else { return }
        turns.markReady()
        CFRunLoopObserverInvalidate(observer)
        ready.fulfill()
      }
    }
    // Only wakes the run loop; the observer checks before it sleeps again.
    let wake = Timer(timeInterval: 0.1, repeats: true) { _ in }
    CFRunLoopAddObserver(CFRunLoopGetMain(), check, .commonModes)
    RunLoop.main.add(wake, forMode: .common)
    defer {
      wake.invalidate()
      CFRunLoopObserverInvalidate(check)
    }
    result = await XCTWaiter.fulfillment(of: [ready], timeout: timeout / .seconds(1))
    turns.markResumed()
  } else {
    result = .timedOut
  }
  try Task.checkCancellation()
  _ = try XCTUnwrap(
    result == .completed && predicate() ? true : nil,
    "Native waiter=\(result); \(turns.summary). " + message(), file: file, line: line)
}

/// The main run-loop turns one native wait saw, reported when it fails.
@MainActor
private final class MainRunLoopTurns {
  static let activities: CFRunLoopActivity = [.afterWaiting, .beforeWaiting, .exit]
  private let start = ContinuousClock.now
  /// When the main thread last woke up or reached a check; it sleeps only after a check.
  private var awake: Duration = .zero
  private var checks = 0
  private var lastCheck: Duration?
  /// The longest time the main thread ran without reaching a check.
  private var longestBusy: Duration = .zero
  private var longestBusyEnd: Duration?
  private var ready: Duration?
  private var resumed: Duration?

  /// Records an observed activity and returns whether the predicate is checked there.
  func observe(_ activity: CFRunLoopActivity) -> Bool {
    let now = start.duration(to: .now)
    guard activity != .afterWaiting else {
      awake = now
      return false
    }
    endBusyStretch(at: now)
    checks += 1
    lastCheck = now
    return true
  }

  func markReady() { ready = start.duration(to: .now) }

  func markResumed() {
    let now = start.duration(to: .now)
    endBusyStretch(at: now)
    resumed = now
  }

  var summary: String {
    "checks=\(checks), lastCheck=\(Self.describe(lastCheck)), "
      + "longestBusy=\(Self.describe(longestBusy)) ending \(Self.describe(longestBusyEnd)), "
      + "ready=\(Self.describe(ready)), resumed=\(Self.describe(resumed))"
  }

  private func endBusyStretch(at now: Duration) {
    if now - awake > longestBusy {
      longestBusy = now - awake
      longestBusyEnd = now
    }
    awake = now
  }

  private static func describe(_ elapsed: Duration?) -> String {
    elapsed.map { String(format: "%.3fs", $0 / .seconds(1)) } ?? "none"
  }
}

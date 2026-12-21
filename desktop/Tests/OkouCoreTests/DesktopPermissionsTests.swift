import AppKit
import XCTest

@testable import OkouCore

final class DesktopPermissionsTests: XCTestCase {
  func testOnlyServingAndSetupNeedFrequentPermissionChecks() {
    func interval(
      active: Bool = false, wantsOnline: Bool = false, granted: Bool = false,
      prompting: Bool = false, observing: Bool = true
    ) -> Duration? {
      DesktopPermissions.checkInterval(
        hostActive: active, wantsOnline: wantsOnline, granted: granted,
        prompting: prompting, observesPrivacy: observing)
    }
    XCTAssertNil(interval())
    XCTAssertNil(interval(granted: true))
    XCTAssertNil(interval(wantsOnline: true, granted: true))
    XCTAssertEqual(interval(active: true, granted: true), .seconds(5))
    XCTAssertEqual(interval(prompting: true), .seconds(1))
    XCTAssertNil(interval(granted: true, prompting: true))
    XCTAssertEqual(interval(wantsOnline: true), .seconds(300))
    XCTAssertEqual(interval(wantsOnline: true, observing: false), .seconds(5))
  }

  @MainActor
  func testConsoleSwitchAndWakeInvalidateGrantsUntilShutdown() {
    var invalidations = 0
    let events = PermissionEvents { invalidations += 1 }
    let center = NSWorkspace.shared.notificationCenter
    center.post(name: NSWorkspace.sessionDidResignActiveNotification, object: nil)
    center.post(name: NSWorkspace.sessionDidBecomeActiveNotification, object: nil)
    center.post(name: NSWorkspace.didWakeNotification, object: nil)
    XCTAssertEqual(invalidations, 3)
    events.stop()
    center.post(name: NSWorkspace.didWakeNotification, object: nil)
    XCTAssertEqual(invalidations, 3)
  }
}

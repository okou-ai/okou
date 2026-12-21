import AppKit
import XCTest

@testable import OkouCore

final class DesktopPermissionsTests: XCTestCase {
  @MainActor
  func testConsoleSwitchAndWakeInvalidateGrantsUntilShutdown() throws {
    var invalidations = 0
    let events = try XCTUnwrap(PermissionEvents { invalidations += 1 })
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

import XCTest

@testable import OkouCore
@testable import ScreenClipboard

@MainActor
final class PrivacyScreenTests: XCTestCase {
  func testLockMustBeConfirmedBeforeTheCoverComesDown() async throws {
    var events: [String] = []
    var locked = false
    let lock = PrivacyLock(
      locked: { locked },
      request: {
        events.append("requested")
        locked = true
      })
    let result = try await lock.exit {
      XCTAssertTrue(locked)
      events.append("uncovered")
    }
    XCTAssertEqual(result, .locked)
    XCTAssertEqual(events, ["requested", "uncovered"])
  }

  func testFailedLockKeepsTheLocalScreenCovered() async throws {
    let lock = PrivacyLock(timeout: .zero, locked: { false }, request: {})
    let result = try await lock.exit { XCTFail("An unlocked desktop must stay covered") }
    XCTAssertEqual(result, .lockFailed)
  }

  func testFreshFilteredStreamUsesNewEpochWithoutChangingSelection() throws {
    var catalog = DisplayCatalog()
    let source = DisplaySource(
      id: 13, bounds: CGRect(x: 0, y: 0, width: 1920, height: 1080), pixelWidth: 3840,
      rotation: 0)
    _ = catalog.update([source], primary: source.id)
    let original = try ComputerDisplays(catalog.packet(flags: 43))
    catalog.restart()
    let filtered = try ComputerDisplays(catalog.packet(flags: 43))
    XCTAssertEqual(filtered.active, original.active)
    XCTAssertEqual(filtered.selection, original.selection)
    XCTAssertGreaterThan(filtered.epoch, original.epoch)
  }
}

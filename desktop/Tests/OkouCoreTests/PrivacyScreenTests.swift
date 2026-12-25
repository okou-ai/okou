import AppKit
import XCTest

@testable import OkouCore
@testable import ScreenClipboard

@MainActor
final class PrivacyScreenTests: XCTestCase {
  func testWindowServerMustListTheCurrentOpaquePanelOnEachDisplay() {
    let left = CGRect(x: -1440, y: 90, width: 1440, height: 900)
    let main = CGRect(x: 0, y: 0, width: 1920, height: 1080)
    let expected = [42: main, 43: left]
    func panel(_ number: Int, _ frame: CGRect, alpha: Double = 1) -> [String: Any] {
      [
        kCGWindowOwnerPID as String: getpid(),
        kCGWindowNumber as String: number,
        kCGWindowLayer as String: NSWindow.Level.screenSaver.rawValue,
        kCGWindowAlpha as String: alpha,
        kCGWindowBounds as String: frame.dictionaryRepresentation,
      ]
    }
    let first = panel(42, main)
    XCTAssertFalse(PrivacyOverlay.containsPanels(expected, in: [first, panel(41, left)]))
    XCTAssertFalse(PrivacyOverlay.containsPanels(expected, in: [first, panel(43, main)]))
    XCTAssertFalse(PrivacyOverlay.containsPanels(expected, in: [first, panel(43, left, alpha: 0.5)]))
    XCTAssertTrue(PrivacyOverlay.containsPanels(expected, in: [panel(43, left), first]))
  }

  func testActivationWaitsForThePanelsAndThenTheCaptureOwner() async throws {
    var visible = false
    var registered = false
    let owner = try await PrivacyActivation().start(
      covered: {
        defer { visible = true }
        return visible
      },
      startFilteredStream: { () -> Int? in
        XCTAssertTrue(visible)
        defer { registered = true }
        return registered ? 42 : nil
      })
    XCTAssertEqual(owner, 42)
  }

  func testMissingPanelsOrOwnerCannotConfirmPrivacy() async throws {
    let activation = PrivacyActivation(timeout: .zero)
    let hidden = try await activation.start(covered: { false }) {
      XCTFail("Capture must wait for the panels")
      return 42
    }
    XCTAssertNil(hidden)
    let missing: Int? = try await activation.start(covered: { true }) { nil }
    XCTAssertNil(missing)
  }

  func testFailedStartOrDisplayChangeDuringStartCannotConfirmPrivacy() async throws {
    let activation = PrivacyActivation()
    let failed: Int? = try await activation.start(covered: { true }) {
      throw CocoaError(.fileReadUnknown)
    }
    XCTAssertNil(failed)
    var covered = true
    let changed = try await activation.start(covered: { covered }) {
      covered = false
      return 42
    }
    XCTAssertNil(changed)
  }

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

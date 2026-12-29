import Foundation
import XCTest

@testable import ScreenClipboard

final class DisplayCatalogTests: XCTestCase {
  private let main = DisplaySource(
    id: 55, bounds: CGRect(x: 0, y: 0, width: 1920, height: 1080), pixelWidth: 3840, rotation: 0)
  private let left = DisplaySource(
    id: 88, bounds: CGRect(x: -1080, y: 0, width: 1080, height: 1920), pixelWidth: 1080,
    rotation: 90)

  func testHandoffRetiresTheOldEpochAndStartsOnThePrimaryDisplay() {
    var catalog = DisplayCatalog()
    _ = catalog.update([main, left], primary: main.id)
    _ = catalog.update([main, left], primary: main.id, requested: 2)
    XCTAssertEqual(catalog.current, left)
    catalog.handoff()
    XCTAssertEqual(catalog.current, main)
    XCTAssertEqual(Array(catalog.packet(flags: 41).prefix(8)), [0, 0, 0, 3, 0, 0, 0, 0])
  }

  func testRefreshDoesNotRedirectInputOrRecycleTargets() {
    var catalog = DisplayCatalog()
    XCTAssertTrue(catalog.update([main], primary: main.id))
    XCTAssertEqual(catalog.active, 1)
    XCTAssertTrue(catalog.update([left, main], primary: main.id))
    XCTAssertEqual(catalog.epoch, 1)
    XCTAssertTrue(catalog.update([main, left], primary: main.id, requested: 2))
    XCTAssertEqual(catalog.current, left)
    XCTAssertEqual(catalog.epoch, 2)
    XCTAssertEqual(
      Array(catalog.packet(flags: 41).prefix(16)),
      [0, 0, 0, 2, 0, 0, 0, 1, 0, 0, 0, 2, 2, 94, 4, 56])
    XCTAssertTrue(catalog.update([main], primary: main.id))
    XCTAssertNil(catalog.current)
    XCTAssertEqual(catalog.active, 0)
    XCTAssertTrue(catalog.update([main, left], primary: main.id, requested: 2))
    XCTAssertNil(catalog.current)
    XCTAssertTrue(catalog.update([main, left], primary: main.id, requested: 3))
    XCTAssertEqual(catalog.current, left)
  }

  func testChangingOnlyThePrimaryDoesNotResetCaptureButMovingItDoes() {
    var catalog = DisplayCatalog()
    _ = catalog.update([main, left], primary: main.id)
    _ = catalog.update([left, main], primary: left.id)
    XCTAssertEqual(catalog.active, 1)
    XCTAssertEqual(catalog.epoch, 1)
    let moved = DisplaySource(
      id: main.id, bounds: main.bounds.offsetBy(dx: 1080, dy: 0), pixelWidth: 3840, rotation: 0)
    _ = catalog.update([moved, left], primary: left.id)
    XCTAssertEqual(catalog.active, 1)
    XCTAssertEqual(catalog.epoch, 2)
    XCTAssertEqual(moved.size(flags: 57).0, 3840)
  }

  func testCaptureRecoveryRenewsTheEpochWithoutSelectingADifferentDisplay() {
    var catalog = DisplayCatalog()
    _ = catalog.update([main, left], primary: main.id)
    _ = catalog.update([main, left], primary: main.id, requested: 2)
    let before = catalog.packet(flags: 41)
    XCTAssertTrue(catalog.update([main, left], primary: main.id, restarting: true))
    XCTAssertEqual(catalog.epoch, 3)
    // Only the epoch changes. The viewer still owns the selection sequence.
    XCTAssertEqual(catalog.packet(flags: 41).dropFirst(4), before.dropFirst(4))

    XCTAssertTrue(catalog.update([main], primary: main.id, restarting: true))
    XCTAssertEqual(catalog.epoch, 4)
    XCTAssertNil(catalog.current)
    XCTAssertEqual(catalog.active, 0)
  }
}

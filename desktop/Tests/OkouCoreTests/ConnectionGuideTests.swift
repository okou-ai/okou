import Foundation
import XCTest

@testable import OkouCore

final class ConnectionGuideTests: XCTestCase {
  func testOnlyTheFirstConfirmedConnectionShowsNextSteps() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let preferences = try Preferences(directory: directory)
    for status in ["offline", "connecting", "error", "stopping", "disabled"] {
      XCTAssertFalse(try preferences.takeConnectionGuide(status: status))
    }
    XCTAssertFalse(FileManager.default.fileExists(atPath: preferences.url.path))
    XCTAssertTrue(try preferences.takeConnectionGuide(status: "online"))
    XCTAssertFalse(try preferences.takeConnectionGuide(status: "online"))
    let reopened = try Preferences(directory: directory)
    XCTAssertFalse(try reopened.takeConnectionGuide(status: "online"))
  }
}

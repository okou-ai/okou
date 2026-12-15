import ChatData
import Foundation
import XCTest

@testable import Okou

@MainActor
final class AIDataSharingConsentTests: XCTestCase {
  func testOnlyTheAccountThatAllowedSharingKeepsItAfterReopening() async throws {
    let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    addTeardownBlock {
      if FileManager.default.fileExists(atPath: directory.path) {
        try FileManager.default.removeItem(at: directory)
      }
    }
    let first = consent(user: "user-a", directory: directory)
    let initiallyGranted = await first.isGranted()
    XCTAssertFalse(initiallyGranted)

    first.grant()
    await first.close().value

    let reopened = await consent(user: "user-a", directory: directory).isGranted()
    XCTAssertTrue(reopened)
    let otherAccount = await consent(user: "user-b", directory: directory).isGranted()
    XCTAssertFalse(otherAccount)
  }

  private func consent(user: String, directory: URL) -> AIDataSharingConsent {
    let owner = AIDataSharingConsent(
      storage: AIDataSharingConsentStorage(
        apiBaseURL: URL(string: "https://consent.invalid")!, userID: user, directory: directory))
    addTeardownBlock { await owner.close().value }
    return owner
  }
}

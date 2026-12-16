import ChatData
import Foundation
import XCTest

@testable import Okou

@MainActor
final class AIDataSharingConsentTests: XCTestCase {
  func testOnlyTheAccountThatAllowedSharingKeepsItAfterReopening() async throws {
    let directory = temporaryDirectory()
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

  func testTurningSharingOffAsksAgainAfterReopening() async throws {
    let directory = temporaryDirectory()
    let allowed = consent(user: "user-a", directory: directory)
    allowed.grant()
    await allowed.close().value

    // Settings shows the saved answer without an action asking first.
    let settings = consent(user: "user-a", directory: directory)
    try await waitForBusinessResult(watching: settings.answer, in: settings.store) {
      self.answer(of: settings) == true
    }
    settings.withdraw()
    XCTAssertEqual(answer(of: settings), false)
    let afterTurningOff = await settings.isGranted()
    XCTAssertFalse(afterTurningOff)
    await settings.close().value

    let reopened = await consent(user: "user-a", directory: directory).isGranted()
    XCTAssertFalse(reopened)
  }

  func testSettingsShowsAnAnswerGivenWhileItIsOpen() async throws {
    let account = consent(user: "user-a", directory: temporaryDirectory())
    try await waitForBusinessResult(watching: account.answer, in: account.store) {
      self.answer(of: account) == false
    }

    // A connector form opened from Settings asks first, and the reader allows sharing.
    let shares = await AIDataSharingGate(consent: account).allows(asking: { true })
    XCTAssertTrue(shares)
    XCTAssertEqual(answer(of: account), true)
  }

  func testAnAccountThatAllowedSharingIsNotAskedAgain() async {
    let allowed = consent(user: "user-a", directory: temporaryDirectory())
    allowed.grant()
    let shares = await AIDataSharingGate(consent: allowed).allows(asking: {
      XCTFail("An account that allowed sharing must not be asked again")
      return false
    })
    XCTAssertTrue(shares)
  }

  func testDontAllowSharesNothingAndTheNextAttemptAsksAgain() async {
    let directory = temporaryDirectory()
    let account = consent(user: "user-a", directory: directory)
    let gate = AIDataSharingGate(consent: account)
    let asked = expectation(description: "Each attempt after Don't Allow asks again")
    asked.expectedFulfillmentCount = 2

    let first = await gate.allows(asking: {
      asked.fulfill()
      return false
    })
    let second = await gate.allows(asking: {
      asked.fulfill()
      return false
    })
    XCTAssertFalse(first)
    XCTAssertFalse(second)
    await fulfillment(of: [asked], timeout: 1)
    await account.close().value

    let reopened = await consent(user: "user-a", directory: directory).isGranted()
    XCTAssertFalse(reopened)
  }

  func testAllowSharesAndTheAccountKeepsTheAnswer() async {
    let directory = temporaryDirectory()
    let account = consent(user: "user-a", directory: directory)

    let shares = await AIDataSharingGate(consent: account).allows(asking: { true })
    XCTAssertTrue(shares)
    await account.close().value

    let reopened = await consent(user: "user-a", directory: directory).isGranted()
    XCTAssertTrue(reopened)
  }

  private func temporaryDirectory() -> URL {
    let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    addTeardownBlock {
      if FileManager.default.fileExists(atPath: directory.path) {
        try FileManager.default.removeItem(at: directory)
      }
    }
    return directory
  }

  private func consent(user: String, directory: URL) -> AIDataSharingConsent {
    let owner = AIDataSharingConsent(
      storage: AIDataSharingConsentStorage(
        apiBaseURL: URL(string: "https://consent.invalid")!, userID: user, directory: directory),
      graph: makeTestWorkspaceGraph())
    addTeardownBlock { await owner.close().value }
    return owner
  }

  /// The answer the Settings switch resolves: nil while the saved one is read.
  private func answer(of consent: AIDataSharingConsent) -> Bool? {
    do { return try consent.store.get(consent.answer) } catch {
      XCTFail("Cannot read the AI data sharing answer: \(error)")
      return nil
    }
  }
}

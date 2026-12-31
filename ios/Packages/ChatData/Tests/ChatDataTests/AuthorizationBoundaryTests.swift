import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@MainActor
final class AuthorizationBoundaryTests: XCTestCase {
  func testChangingAnExistingShareToPrivateUsesTheReviewedRevision() async throws {
    let trace = RequestEvidence()
    let path = "/api/shared-threads/\(fixtureThread)/visibility"
    let api = trace.server { req in
      try req.require("PUT", path)
      return try .init(json: [
        "id": fixtureThread, "audience": "private", "revision": eventIdentity(8)
      ])
    }
    let saved = try await api.client.changeChatShareVisibility(
      id: fixtureThread, audience: .private, revision: eventIdentity(7))
    XCTAssertEqual(try trace.single().fields()["expectedRevision"]?.string, eventIdentity(7))
    XCTAssertEqual(saved.revision, eventIdentity(8))
    XCTAssertEqual(saved.audience, .private)
  }

  func testAConflictCannotPublishARevisedShareWithoutRenewedApproval() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("PUT", "/api/shared-threads/\(fixtureThread)/visibility")
      return .init(status: 409, errorCode: "CONFLICT", message: "Changed elsewhere")
    }
    do {
      _ = try await api.client.changeChatShareVisibility(
        id: fixtureThread, audience: .public, revision: nil)
      XCTFail("Outdated share published")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 409) }
    XCTAssertEqual(try trace.single().fields()["expectedRevision"], .null)
  }
}

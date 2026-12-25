import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@MainActor
final class AuthorizationBoundaryTests: XCTestCase {
  private func review(_ link: String = PermissionHTTPFixture.actionURL()) throws
    -> ChatPermissionAction
  {
    let origin = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let url = try XCTUnwrap(ChatPermissionAction.trustedURL(link, webURL: origin))
    return try XCTUnwrap(ChatPermissionAction(url: url, threadID: PermissionHTTPFixture.threadID))
  }

  func testAChatCannotResumeAnotherThreadsPermissionCard() throws {
    let path = PermissionHTTPFixture.actionURL()
    let url = try XCTUnwrap(URL(string: path))
    XCTAssertNil(ChatPermissionAction(url: url, threadID: fixtureThread))
    XCTAssertEqual(try review(path).callbackPrompt, "Continue after permission")
  }

  func testUntrustedSitesCannotPresentNativePermissionUI() throws {
    let origin = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let path = PermissionHTTPFixture.actionURL()
    let site = "https://app.example.invalid.unrelated.invalid"
    XCTAssertNil(ChatPermissionAction.trustedURL(site + path, webURL: origin))
    XCTAssertNotNil(
      ChatPermissionAction.trustedURL("https://platform.example.invalid" + path, webURL: origin))
  }

  func testTheWrongWorkspaceCannotEvenReadAnApprovalsCurrentGrants() async throws {
    let fixture = PermissionHTTPFixture()
    let link = PermissionHTTPFixture.actionURL().replacingOccurrences(
      of: ChatHTTPFixture.workspaceID, with: "org_another")
    let action = try review(link)
    do {
      _ = try await ChatPermissions(client: fixture.http.client).load(action)
      XCTFail("Cross-workspace permission read")
    } catch ChatError.invalidContract(let detail) { XCTAssertTrue(detail.contains("workspace")) }
    XCTAssertTrue(fixture.state.withLock { $0.requests.isEmpty })
  }

  func testAStaleCallbackIsRejectedEvenWhenThePermissionCatalogStillMatches() async throws {
    var state = PermissionHTTPFixture.State()
    state.metadataThreadID = fixtureThread
    let fixture = PermissionHTTPFixture(initial: state)
    let service = ChatPermissions(client: fixture.http.client)
    let action = try review()
    let reviewed = try await service.load(action)
    do {
      _ = try await service.apply(action, duration: .hour, reviewing: reviewed)
      XCTFail("Mismatched chat accepted")
    } catch ChatError.invalidContract(let detail) { XCTAssertTrue(detail.contains("chat")) }
    XCTAssertTrue(fixture.state.withLock { $0.requests.allSatisfy { $0.httpMethod == "GET" } })
  }

  func testAWithdrawnCatalogEntryCannotBeGrantedFromAnOldMessage() async throws {
    var state = PermissionHTTPFixture.State()
    state.missingMetadata = true
    let fixture = PermissionHTTPFixture(initial: state)
    let service = ChatPermissions(client: fixture.http.client)
    let action = try review()
    let snapshot = try await service.load(action)
    XCTAssertNil(snapshot.metadata)
    do {
      _ = try await service.apply(action, duration: .always, reviewing: snapshot)
      XCTFail("Retired permission was granted")
    } catch ChatError.invalidContract(let detail) { XCTAssertTrue(detail.contains("available")) }
    XCTAssertEqual(fixture.state.withLock { $0.grants }, "[]")
  }

  func testAValidTemporaryGrantIsNeverSilentlyExtended() async throws {
    var state = PermissionHTTPFixture.State()
    state.grants = PermissionHTTPFixture.grant(expiration: "2099-12-01T00:00:00Z")
    let fixture = PermissionHTTPFixture(initial: state)
    let service = ChatPermissions(client: fixture.http.client)
    let request = try review()
    let current = try await service.load(request)
    let saved = try await service.apply(request, duration: .always, reviewing: current)
    XCTAssertNotNil(saved.grants.first?.expiresAt)
    XCTAssertEqual(saved.grants, current.grants)
    XCTAssertFalse(fixture.state.withLock { $0.requests.contains { $0.httpMethod == "PUT" } })
  }

  func testExplicitDenialRemovesAnExistingAllowWithoutAnExpiry() async throws {
    var state = PermissionHTTPFixture.State()
    state.grants = PermissionHTTPFixture.grant()
    let fixture = PermissionHTTPFixture(initial: state)
    let service = ChatPermissions(client: fixture.http.client)
    let request = try review(PermissionHTTPFixture.actionURL(action: "deny"))
    let current = try await service.load(request)
    let saved = try await service.apply(request, duration: .day, reviewing: current)
    XCTAssertEqual(saved.grants.map(\.action), [.deny])
    XCTAssertNil(saved.grants.first?.expiresAt)
    let writes = fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" } }
    let grant = try XCTUnwrap(writes.first?.fields()["grants"]?.elements?.first)
    XCTAssertEqual(grant["permission"]?.string, "mail.send")
    XCTAssertNil(grant["expiresIn"])
  }

  func testAnExpiredGrantUsesTheDurationActuallyChosenOnThePhone() async throws {
    var state = PermissionHTTPFixture.State()
    state.grants = PermissionHTTPFixture.grant(expiration: "2001-01-01T00:00:00Z")
    let fixture = PermissionHTTPFixture(initial: state)
    let service = ChatPermissions(client: fixture.http.client)
    let request = try review()
    let current = try await service.load(request)
    let saved = try await service.apply(request, duration: .week, reviewing: current)
    let write = try XCTUnwrap(
      fixture.state.withLock { $0.requests.first { $0.httpMethod == "PUT" } })
    XCTAssertEqual(try write.fields()["grants"]?.elements?.first?["expiresIn"]?.string, "7d")
    XCTAssertTrue(try XCTUnwrap(saved.grants.first).isActive(at: .now))
  }

  func testBatchReviewPreservesGrantsAddedByAnotherClientWhileTheSheetWasOpen() async throws {
    let fixture = PermissionBatchHTTPFixture(onUnhandledRequest: { XCTFail($0) })
    let service = ChatBatchPermissions(client: fixture.http.client)
    let action = try XCTUnwrap(
      ChatPermissionBatchAction(
        value: fixture.link, webURL: fixture.http.baseURL,
        threadID: PermissionBatchHTTPFixture.threadID))
    let review = try await service.load(action)
    XCTAssertEqual(review.allowedCount, 0)
    fixture.state.withLock { $0.grants.append(.init()) }
    let approved = try await service.apply(action, duration: .hour, reviewing: review)
    XCTAssertTrue(approved.allAllowed)
    let grants = fixture.state.withLock { $0.grants }
    XCTAssertEqual(grants.count, 4)
    let existing = try XCTUnwrap(grants.first { $0.permission == "mail.read" })
    XCTAssertNil(existing.expiresAt)
    XCTAssertEqual(grants.filter { $0.expiresAt != nil }.count, 3)
  }

  func testUnavailableConnectorPreventsPartialBatchAuthorization() async throws {
    var state = PermissionBatchHTTPFixture.State()
    state.metadataStatus["google-drive"] = 404
    let fixture = PermissionBatchHTTPFixture(initial: state, onUnhandledRequest: { XCTFail($0) })
    let service = ChatBatchPermissions(client: fixture.http.client)
    let action = try XCTUnwrap(
      ChatPermissionBatchAction(
        value: fixture.link, webURL: fixture.http.baseURL,
        threadID: PermissionBatchHTTPFixture.threadID))
    let snapshot = try await service.load(action)
    XCTAssertFalse(snapshot.complete)
    do {
      _ = try await service.apply(action, duration: .always, reviewing: snapshot)
      XCTFail("Incomplete review still granted access")
    } catch ChatError.invalidContract(let detail) { XCTAssertTrue(detail.contains("available")) }
    XCTAssertTrue(fixture.state.withLock { $0.grants.isEmpty })
  }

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

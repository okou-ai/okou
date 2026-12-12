import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import ChatData

final class ChatConnectorAccessTests: XCTestCase {
  private typealias FixtureData = ConnectorHTTPFixtures

  func testMemberPolicyUsesEffectiveEligibility() async throws {
    let fixture = makeFixture()
    let service = ChatComposerAccess(client: fixture.http.client)
    let target = ChatConnectorTarget.builtin("slack")
    try await service.setAccountPolicy(
      target: target, connectionID: FixtureData.siblingID, policy: .allowDay)
    let policies = try await service.accountPolicies(target: target)
    let saved = try XCTUnwrap(policies.first { $0.connectionId == FixtureData.siblingID })
    XCTAssertTrue(saved.enabled)
    XCTAssertNotNil(saved.expiresAt)
    try await service.setAccountPolicy(
      target: target, connectionID: FixtureData.accountID, policy: .deny)
    let writes = fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" } }
    XCTAssertEqual(
      writes.map { $0.url?.path },
      [FixtureData.siblingID, FixtureData.accountID].map {
        "/api/connector-account-access/\($0)/policy"
      })
    let connectors = try await service.connectors()
    let access = try XCTUnwrap(connectors.first?.access)
    XCTAssertEqual(access.accounts.filter(\.enabled).map(\.id), [FixtureData.siblingID])
  }

  func testPermissionActionWritesMemberScopeAndExactDurationThenReadsBack() async throws {
    let fixture = makeFixture()
    let client = fixture.http.client
    let service = ChatPermissions(client: client)
    let link =
      "/connectors/permissions?orgId=\(ChatHTTPFixture.workspaceID)&userId=\(ChatHTTPFixture.userID)"
      + "&connectorSlug=slack&permission=read"
    let url = try XCTUnwrap(ChatPermissionAction.trustedURL(link, webURL: fixture.http.baseURL))
    let action = try XCTUnwrap(ChatPermissionAction(url: url, threadID: FixtureData.threadID))
    let reviewed = try await service.load(action)
    let receipt = try await service.apply(action, duration: .day, reviewing: reviewed)
    let saved = try await service.load(action)
    XCTAssertEqual(receipt.grants, saved.grants)
    XCTAssertEqual(saved.metadata?.policy(for: "read", grants: saved.grants, at: .now), .allow)
    _ = try await service.apply(action, duration: .week, reviewing: saved)
    let writes = fixture.state.withLock { $0.requests.filter { $0.httpMethod == "PUT" } }
    XCTAssertEqual(writes.map { $0.url?.path }, ["/api/connector-permissions"])
    let request = try XCTUnwrap(writes.first)
    let body = try XCTUnwrap(
      JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
    XCTAssertEqual(Set(body.keys), ["target", "mode", "grants"])
    let grants = try XCTUnwrap(body["grants"] as? [[String: String]])
    XCTAssertEqual(body["mode"] as? String, "patch")
    XCTAssertEqual(grants, [["permission": "read", "action": "allow", "expiresIn": "24h"]])
  }

  func testMemberApprovalGrantsTheExactAccount() async throws {
    let fixture = makeFixture()
    let client = fixture.http.client
    let action = try XCTUnwrap(
      ChatConnectorAction.parse(
        "/connectors/accounts/\(FixtureData.siblingID)/member-approval?kind=builtin&connectorSlug=slack&threadId=\(FixtureData.threadID)&requestId=\(UUID().uuidString)&callbackPrompt=Continue",
        webURL: URL(string: "https://app.okou.ai")!,
        threadID: FixtureData.threadID))
    let service = ChatConnectorService(client: client)
    let initial = try await service.status(action)
    let status = try XCTUnwrap(initial)
    XCTAssertFalse(status.memberAccessAllowed)
    try await service.approve(action, status: status)
    let readback = try await service.status(action)
    let accepted = try XCTUnwrap(readback)
    XCTAssertTrue(accepted.memberAccessAllowed)
    let approvals = fixture.state.withLock { $0.requests.filter { $0.httpMethod == "POST" } }
    XCTAssertEqual(
      approvals.map { $0.url?.path },
      ["/api/connector-account-access/\(FixtureData.siblingID)/approve"])
    let settings = ChatComposerAccess(client: client)
    let policies = try await settings.accountPolicies(target: .builtin("slack"))
    let approved = try XCTUnwrap(policies.first { $0.connectionId == FixtureData.siblingID })
    XCTAssertTrue(approved.enabled)
    XCTAssertNotNil(approved.expiresAt)
  }

  private func makeFixture(_ state: ConnectorAccessHTTPFixture.State = .init())
    -> ConnectorAccessHTTPFixture
  {
    ConnectorAccessHTTPFixture(initial: state, onUnhandledRequest: { XCTFail($0) })
  }
}

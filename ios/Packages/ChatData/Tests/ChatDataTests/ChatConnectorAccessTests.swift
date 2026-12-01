import ChatDataTestSupport
import Foundation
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
    let access = try await service.connectorAccess(
      target: target, threadID: nil)
    XCTAssertEqual(access.currentConnectionId, FixtureData.siblingID)
  }

  func testEligibilityChangesPreserveTheSavedChatAccount() async throws {
    let fixture = makeFixture()
    let service = ChatComposerAccess(client: fixture.http.client)
    let target = ChatConnectorTarget.builtin("slack")
    try await service.setAccountPolicy(
      target: target, connectionID: FixtureData.siblingID, policy: .allowAlways)
    try await service.setCurrentAccount(
      target: target, connectionID: FixtureData.siblingID, threadID: FixtureData.threadID)
    let other = try await service.connectorAccess(target: target, threadID: FixtureData.attemptID)
    XCTAssertEqual(other.currentConnectionId, FixtureData.accountID)

    try await service.setAccountPolicy(
      target: target, connectionID: FixtureData.siblingID, policy: .deny)
    let denied = try await service.connectorAccess(target: target, threadID: FixtureData.threadID)
    XCTAssertEqual(denied.currentConnectionId, FixtureData.accountID)
    try await service.setAccountPolicy(
      target: target, connectionID: FixtureData.siblingID, policy: .allowAlways)
    let restored = try await service.connectorAccess(target: target, threadID: FixtureData.threadID)
    XCTAssertEqual(restored.currentConnectionId, FixtureData.siblingID)
  }

  func testMemberPermissionsWorkWithAllAccountsOffAndPreserveOtherRulesAcrossChatsAndAccounts()
    async throws
  {
    var state = ConnectorAccessHTTPFixture.State()
    state.enabled = [FixtureData.accountID: false, FixtureData.siblingID: false]
    state.defaultID = nil
    state.grants = [
      ConnectorAccessHTTPFixture.Grant(
        permission: "write", action: "allow", expiresAt: "2098-01-01T00:00:00.000Z")
    ]
    let fixture = makeFixture(state)
    let service = ChatComposerAccess(client: fixture.http.client)
    let before = try await service.permissions(slug: "slack")
    let expiration = before.grants.first { $0.permission == "write" }?.expiresAt
    try await service.savePermissions(
      slug: "slack",
      edits: [ChatPermissionEdit(permission: "read", action: "allow", expiresIn: "24h")])
    let saved = try await service.permissions(slug: "slack")
    XCTAssertEqual(
      saved.metadata.policy(for: "read", grants: saved.grants, at: .now), .allow)
    XCTAssertEqual(saved.grants.first { $0.permission == "write" }?.expiresAt, expiration)
    let off = try await service.connectorAccess(
      target: .builtin("slack"), threadID: FixtureData.threadID)
    XCTAssertFalse(off.available)
    XCTAssertNil(off.currentConnectionId)
    try await service.setAccountPolicy(
      target: .builtin("slack"), connectionID: FixtureData.siblingID, policy: .allowAlways)
    try await service.setCurrentAccount(
      target: .builtin("slack"), connectionID: FixtureData.siblingID, threadID: FixtureData.threadID
    )
    let afterSwitch = try await service.permissions(slug: "slack")
    XCTAssertEqual(afterSwitch.grants, saved.grants)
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
    let request = try XCTUnwrap(
      fixture.state.withLock {
        $0.requests.first {
          $0.url!.path == "/api/connector-permissions" && $0.httpMethod == "PUT"
        }
      })
    let body = try XCTUnwrap(
      JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
    XCTAssertEqual(Set(body.keys), ["target", "mode", "grants"])
    let grants = try XCTUnwrap(body["grants"] as? [[String: String]])
    XCTAssertEqual(grants.first?["expiresIn"], "24h")
  }

  func testMemberApprovalAllowsTheAccountAcrossChatsAndOnlySwitchesTheRequestingChat() async throws
  {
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
    XCTAssertFalse(status.selected)
    try await service.select(action, status: status)
    let readback = try await service.status(action)
    let accepted = try XCTUnwrap(readback)
    XCTAssertTrue(accepted.selected)
    let settings = ChatComposerAccess(client: client)
    let other = try await settings.connectorAccess(
      target: .builtin("slack"), threadID: FixtureData.attemptID)
    XCTAssertEqual(other.currentConnectionId, FixtureData.accountID)
    let policies = try await settings.accountPolicies(target: .builtin("slack"))
    let approved = try XCTUnwrap(policies.first { $0.connectionId == FixtureData.siblingID })
    XCTAssertTrue(approved.enabled)
    XCTAssertNotNil(approved.expiresAt)
  }

  func testBuiltinAndCustomConnectionsMakeAccountsAvailableToChatsByDefault() async throws {
    for custom in [false, true] {
      var state = ConnectorAccessHTTPFixture.State()
      state.custom = custom
      state.accountIDs = []
      state.defaultID = nil
      state.enabled = [:]
      let fixture = makeFixture(state)
      let service = ChatConnectorService(client: fixture.http.client)
      let action = ChatConnectorAction.configuration(
        target: custom ? .custom(FixtureData.customID) : .builtin("slack"),
        threadID: nil)
      let initial = try await service.status(action)
      let status = try XCTUnwrap(initial)
      let result = try await service.start(
        status: status, method: status.builtin?.authMethods.first, values: [:], options: [:]
      )
      let accountID = try result.operatedID
      let readback = try await service.status(action.confirming(accountID: accountID))
      let completed = try XCTUnwrap(readback)
      XCTAssertTrue(completed.connected)
      let policies = try await ChatComposerAccess(client: fixture.http.client).accountPolicies(
        target: completed.target)
      XCTAssertTrue(try XCTUnwrap(policies.first).enabled)
    }
  }

  private func makeFixture(_ state: ConnectorAccessHTTPFixture.State = .init())
    -> ConnectorAccessHTTPFixture
  {
    ConnectorAccessHTTPFixture(initial: state, onUnhandledRequest: { XCTFail($0) })
  }
}

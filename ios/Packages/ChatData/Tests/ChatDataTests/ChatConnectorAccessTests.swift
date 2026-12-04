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
    let connectors = try await service.connectors()
    let access = try XCTUnwrap(connectors.first?.access)
    XCTAssertEqual(access.accounts.filter(\.enabled).map(\.id), [FixtureData.siblingID])
  }

  func testMemberPermissionsWorkWithAllAccountsOffAndSurvivePolicyChanges() async throws {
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
    let connectors = try await service.connectors()
    XCTAssertFalse(try XCTUnwrap(connectors.first?.access).available)
    try await service.setAccountPolicy(
      target: .builtin("slack"), connectionID: FixtureData.siblingID, policy: .allowAlways)
    let afterPolicyChange = try await service.permissions(slug: "slack")
    XCTAssertEqual(afterPolicyChange.grants, saved.grants)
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
    let settings = ChatComposerAccess(client: client)
    let policies = try await settings.accountPolicies(target: .builtin("slack"))
    let approved = try XCTUnwrap(policies.first { $0.connectionId == FixtureData.siblingID })
    XCTAssertTrue(approved.enabled)
    XCTAssertNotNil(approved.expiresAt)
  }

  func testAccessFixtureRejectsAccountWritesOutsideTheCanonicalAPIPath() async throws {
    struct ApprovalBody: Encodable { let target: ChatConnectorTarget }
    struct PolicyBody: Encodable {
      let target: ChatConnectorTarget
      let policy: String
    }
    let reports = Mutex<[String]>([])
    let fixture = ConnectorAccessHTTPFixture(onUnhandledRequest: { message in
      reports.withLock { $0.append(message) }
    })
    let target = ChatConnectorTarget.builtin("slack")
    let account = "connector-account-access/\(FixtureData.siblingID)"
    let approval = try JSONEncoder().encode(ApprovalBody(target: target))
    let policy = try JSONEncoder().encode(PolicyBody(target: target, policy: "allow-always"))
    // The routes exist only under /api; a fixture that accepts another prefix hides a 404.
    for (method, path, body) in [
      ("POST", "/v1/\(account)/approve", approval), ("PUT", "/v1/\(account)/policy", policy)
    ] {
      let url = try XCTUnwrap(URL(string: fixture.http.baseURL.absoluteString + path))
      var request = URLRequest(url: url)
      request.httpMethod = method
      request.httpBody = body
      do {
        _ = try await fixture.http.session.data(for: request)
        XCTFail("The fixture accepted \(method) \(path)")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .unsupportedURL)
      }
      XCTAssertTrue(
        reports.withLock { messages in
          let reported = messages.contains { $0.contains("\(method) \(url.absoluteString)") }
          messages.removeAll()
          return reported
        })
    }
    let policies = try await ChatComposerAccess(client: fixture.http.client).accountPolicies(
      target: target)
    XCTAssertEqual(policies.first { $0.connectionId == FixtureData.siblingID }?.enabled, false)
    XCTAssertTrue(reports.withLock { $0.isEmpty })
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

import Foundation
import XCTest

@testable import OkouCore

private final class ApprovalURLProtocol: URLProtocol, @unchecked Sendable {
  private static let lock = NSLock()
  private nonisolated(unsafe) static var handler: (@Sendable (URLRequest) -> (Int, Data))?

  static func setHandler(_ block: @escaping @Sendable (URLRequest) -> (Int, Data)) {
    lock.withLock { handler = block }
  }

  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

  override func startLoading() {
    let block = Self.lock.withLock { Self.handler }
    guard let block else { return }
    let (status, data) = block(request)
    let response = HTTPURLResponse(
      url: request.url!, statusCode: status, httpVersion: nil,
      headerFields: ["Content-Type": "application/json"])!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: data)
    client?.urlProtocolDidFinishLoading(self)
  }

  override func stopLoading() {}
}

final class DesktopApprovalTests: XCTestCase, @unchecked Sendable {
  private func makeClient() -> (DesktopApprovalClient, URLSession) {
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [ApprovalURLProtocol.self]
    let session = URLSession(configuration: config)
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "1.72.9", session: session)
    let client = DesktopApprovalClient(api: api) { _ in "test-token" }
    return (client, session)
  }

  func testDurationLabels() {
    XCTAssertEqual(DesktopApprovalDurationLabel.buttonTitle(for: "1h"), "Allow for 1 hour")
    XCTAssertEqual(DesktopApprovalDurationLabel.buttonTitle(for: "14d"), "Allow for 14 days")
    XCTAssertEqual(DesktopApprovalDurationLabel.buttonTitle(for: "24h"), "Allow for 24 hours")
    XCTAssertEqual(DesktopApprovalDurationLabel.buttonTitle(for: "always"), "Always allow")
    XCTAssertEqual(DesktopApprovalDurationLabel.menuTitle(for: "15m"), "15 minutes")
    XCTAssertEqual(DesktopApprovalDurationLabel.menuTitle(for: "14d"), "14 days")
    XCTAssertEqual(DesktopApprovalDurationLabel.menuTitle(for: "30d"), "30 days")
  }

  func testLoadsGroupedViewAndHandlesExpired404() async throws {
    let actionId = "f0000000-0000-4000-a000-000000000901"
    let (client, session) = makeClient()
    defer { session.invalidateAndCancel() }

    ApprovalURLProtocol.setHandler { request in
      XCTAssertEqual(request.url?.path, "/api/chat/actions/\(actionId)")
      XCTAssertEqual(request.url?.query, "details=grouped")
      let body = """
      {
        "actionId": "\(actionId)",
        "schemaVersion": 1,
        "threadId": null,
        "request": {
          "actionType": "connector.permission",
          "arguments": {
            "items": [
              { "connectorSlug": "slack", "permission": "write" }
            ]
          }
        },
        "status": "pending",
        "expiresAt": "2031-02-01T12:00:00.000Z",
        "continued": false,
        "dialog": {
          "title": "Allow Slack permissions?",
          "description": "Applies to this workspace.",
          "details": ["Preview Work"],
          "groups": [
            {
              "type": "group",
              "icon": "connector",
              "title": "slack",
              "items": [{ "label": "write" }],
              "previewCount": 1
            }
          ],
          "reviewRequired": true,
          "actions": [
            { "id": "approve", "durations": ["1h", "24h"] },
            { "id": "deny" }
          ]
        }
      }
      """
      return (200, Data(body.utf8))
    }

    let loaded = try await client.load(actionId: actionId)
    guard case .loaded(let view) = loaded else {
      XCTFail("Expected .loaded, got \(loaded)")
      return
    }
    XCTAssertEqual(view.actionType, "connector.permission")
    XCTAssertEqual(view.permissions, [DesktopApprovalPermissionRef(slug: "slack", name: "write")])
    XCTAssertEqual(view.permissionSlugs, ["slack"])
    XCTAssertEqual(view.dialog.groups.count, 1)
    XCTAssertEqual(view.dialog.groups[0].previewCount, 1)
    XCTAssertEqual(view.approveOption?.durations, ["1h", "24h"])
    XCTAssertTrue(view.canDeny)
    XCTAssertTrue(view.supportsDirectDecision)
    XCTAssertFalse(view.requiresWebReview)

    ApprovalURLProtocol.setHandler { _ in (404, Data("{}".utf8)) }
    let missing = try await client.load(actionId: actionId)
    XCTAssertEqual(missing, .expired)
  }

  func testPermissionCatalogLookup() async throws {
    let (client, session) = makeClient()
    defer { session.invalidateAndCancel() }

    ApprovalURLProtocol.setHandler { request in
      XCTAssertEqual(request.url?.path, "/api/connector-catalog/slack/permissions")
      let body = """
      {
        "permissions": {
          "connectorSlug": "slack",
          "label": "Slack",
          "permissions": [
            { "name": "read", "description": "Read messages" },
            { "name": "write", "description": "Send messages" }
          ]
        }
      }
      """
      return (200, Data(body.utf8))
    }

    let catalog = try await client.permissionCatalog(slug: "slack")
    XCTAssertEqual(catalog?.label, "Slack")
    XCTAssertEqual(catalog?.explanation(for: "write"), "Send messages")
    XCTAssertNil(catalog?.explanation(for: "unknown"))
  }

  func testDecisionHandlesHandoff202Reverification403AndChanged409() async throws {
    let actionId = "f0000000-0000-4000-a000-000000000902"
    let (client, session) = makeClient()
    defer { session.invalidateAndCancel() }

    ApprovalURLProtocol.setHandler { _ in
      (202, Data(#"{"url":"https://app.okou.ai/authorize/test"}"#.utf8))
    }
    let handoff = try await client.submitChoice(actionId: actionId, choice: "open")
    XCTAssertEqual(handoff, .handoff(URL(string: "https://app.okou.ai/authorize/test")!))

    ApprovalURLProtocol.setHandler { _ in
      (403, Data(#"{"error":{"code":"REVERIFICATION_REQUIRED","message":"Verify"}}"#.utf8))
    }
    let reverify = try await client.decide(actionId: actionId, allow: true, duration: "1h")
    XCTAssertEqual(reverify, .reverificationRequired)

    ApprovalURLProtocol.setHandler { _ in (409, Data("{}".utf8)) }
    let changed = try await client.decide(actionId: actionId, allow: true, duration: "1h")
    XCTAssertEqual(changed, .changed)
  }

  private final class RefreshRecorder: @unchecked Sendable {
    private let lock = NSLock()
    private var flags: [Bool] = []

    func record(_ value: Bool) {
      lock.withLock { flags.append(value) }
    }

    var values: [Bool] {
      lock.withLock { flags }
    }
  }

  func testSubmitChoiceForwardsForceRefreshToken() async throws {
    let actionId = "f0000000-0000-4000-a000-000000000906"
    let recorder = RefreshRecorder()
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [ApprovalURLProtocol.self]
    let session = URLSession(configuration: config)
    defer { session.invalidateAndCancel() }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "1.72.9", session: session)
    let client = DesktopApprovalClient(api: api) { forceRefresh in
      recorder.record(forceRefresh)
      return forceRefresh ? "fresh-token" : "cached-token"
    }

    ApprovalURLProtocol.setHandler { _ in
      (403, Data(#"{"error":{"code":"REVERIFICATION_REQUIRED","message":"Verify"}}"#.utf8))
    }
    let initial = try await client.submitChoice(actionId: actionId, choice: "approve")
    XCTAssertEqual(initial, .reverificationRequired)

    ApprovalURLProtocol.setHandler { request in
      XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fresh-token")
      return (202, Data(#"{"url":"https://app.okou.ai/authorize/refreshed"}"#.utf8))
    }
    let retried = try await client.submitChoice(
      actionId: actionId, choice: "approve", forceRefreshToken: true)
    XCTAssertEqual(retried, .handoff(URL(string: "https://app.okou.ai/authorize/refreshed")!))
    XCTAssertEqual(recorder.values, [false, true])
  }

  func testWebOnlyAndHandoffRoutingClassification() {
    for webType in [
      "email.review", "drive.upload", "mcp.elicitation",
      "connector.authorize", "channel.connect", "wallet.connect",
    ] {
      let view = DesktopApprovalView(
        actionId: "f0000000-0000-4000-a000-000000000903",
        threadId: nil,
        actionType: webType,
        status: "pending",
        expiresAt: "2031-02-01T12:00:00.000Z",
        continued: false,
        dialog: DesktopApprovalDialog(
          title: "Review", description: "Open in Okou",
          actions: [DesktopApprovalActionOption(id: "approve"), DesktopApprovalActionOption(id: "deny")]))
      XCTAssertTrue(view.requiresWebReview, "\(webType) must stay on web")
      XCTAssertFalse(view.supportsDirectDecision, "\(webType) must not allow direct native decision")
    }

    let workspaceOAuth = DesktopApprovalView(
      actionId: "f0000000-0000-4000-a000-000000000904",
      threadId: nil,
      actionType: "google.workspace",
      status: "pending",
      expiresAt: "2031-02-01T12:00:00.000Z",
      continued: false,
      dialog: DesktopApprovalDialog(
        title: "Google Workspace", description: "Review",
        actions: [DesktopApprovalActionOption(id: "workspace"), DesktopApprovalActionOption(id: "deny")]))
    XCTAssertTrue(workspaceOAuth.requiresWebReview)
    XCTAssertFalse(workspaceOAuth.supportsDirectDecision)

    let openHandoff = DesktopApprovalView(
      actionId: "f0000000-0000-4000-a000-000000000905",
      threadId: nil,
      actionType: "connector.connect",
      status: "pending",
      expiresAt: "2031-02-01T12:00:00.000Z",
      continued: false,
      dialog: DesktopApprovalDialog(
        title: "Connect", description: "Continue in browser",
        actions: [DesktopApprovalActionOption(id: "open"), DesktopApprovalActionOption(id: "deny")]))
    XCTAssertTrue(openHandoff.supportsOpenHandoff)
    XCTAssertFalse(openHandoff.requiresWebReview)
  }
}

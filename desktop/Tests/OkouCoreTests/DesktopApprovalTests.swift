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
    XCTAssertEqual(DesktopApprovalDurationLabel.buttonTitle(for: "24h"), "Allow for 24 hours")
    XCTAssertEqual(DesktopApprovalDurationLabel.buttonTitle(for: "always"), "Always allow")
    XCTAssertEqual(DesktopApprovalDurationLabel.menuTitle(for: "15m"), "15 minutes")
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
        "request": { "actionType": "connector.account", "arguments": {} },
        "status": "pending",
        "expiresAt": "2031-02-01T12:00:00.000Z",
        "continued": false,
        "dialog": {
          "title": "Allow access to openai?",
          "description": "Account access applies to all chats.",
          "details": ["Preview Work"],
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
    XCTAssertEqual(view.actionType, "connector.account")
    XCTAssertEqual(view.dialog.title, "Allow access to openai?")
    XCTAssertEqual(view.dialog.details, ["Preview Work"])
    XCTAssertEqual(view.approveOption?.durations, ["1h", "24h"])
    XCTAssertTrue(view.canDeny)
    XCTAssertTrue(view.supportsDirectDecision)

    ApprovalURLProtocol.setHandler { _ in (404, Data("{}".utf8)) }
    let missing = try await client.load(actionId: actionId)
    XCTAssertEqual(missing, .expired)
  }

  func testDecisionHandlesReverification403AndChanged409() async throws {
    let actionId = "f0000000-0000-4000-a000-000000000902"
    let (client, session) = makeClient()
    defer { session.invalidateAndCancel() }

    ApprovalURLProtocol.setHandler { _ in
      (403, Data(#"{"error":{"code":"REVERIFICATION_REQUIRED","message":"Verify"}}"#.utf8))
    }
    let reverify = try await client.decide(actionId: actionId, allow: true, duration: "1h")
    XCTAssertEqual(reverify, .reverificationRequired)

    ApprovalURLProtocol.setHandler { _ in (409, Data("{}".utf8)) }
    let changed = try await client.decide(actionId: actionId, allow: true, duration: "1h")
    XCTAssertEqual(changed, .changed)
  }
}

import CCState
import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

private typealias GmailFixtures = ConnectorHTTPFixtures
private let threadID = GmailFixtures.threadID
private let eventID = "a8d20698-45ba-44f3-b626-231c5d1f4677"
private let path = "/api/web/chats/\(threadID)/gmail-attachments/\(eventID)"
private let url =
  "/chats/\(threadID)#gmail-attachment?connectionId=\(GmailFixtures.siblingID)"
  + "&messageId=abc01&from=a%2Bb%40example.org&file=a+b.pdf&file=%E5%9B%BE%2B.png"
private let ready = #"{"kind":"ready"}"#
private let addAccountResponse =
  #"{"kind":"connect","email":"me@example.org","account":{"intent":"add"}}"#
private let reconnect = """
  {"kind":"connect","email":"me@example.org","account":{"intent":"reconnect","connectionId":"\(GmailFixtures.accountID)"}}
  """

extension GmailAttachmentStore {
  fileprivate func approve(_ reviewed: ChatGmailAttachmentAccess) async {
    await approve(reviewed) { true }
  }
}

@MainActor
final class GmailAttachmentTests: XCTestCase {
  private func card() throws -> ChatGmailAttachmentRequest {
    try XCTUnwrap(
      ChatGmailAttachmentRequest(
        source: "Request\n\n[Review](\(url))", threadID: threadID, eventID: eventID))
  }

  private func makeCard(
    _ fixture: ChatHTTPFixture, connector: ConnectorActionStore,
    enabled: Bool = true, continued: @escaping @MainActor () async -> Void = {}
  ) throws -> GmailAttachmentStore {
    let model = GmailAttachmentStore(
      card: try card(), client: fixture.client, graph: connector.graph,
      enabled: Computed { _ in enabled }, connectors: connector, didFail: { _ in },
      didContinue: continued, retain: { _ in }, release: {})
    model.activate()
    return model
  }

  func testOriginalLinkAndOnlySafeUniqueFilesFromOneMessage() throws {
    let request = try card()
    XCTAssertEqual(request.sourceURL, url)
    XCTAssertEqual(request.filenames, ["a b.pdf", "图+.png"])
    XCTAssertEqual(request.sender, "a+b@example.org")
    for source in [
      "https://foreign.invalid\(url)", url.replacingOccurrences(of: threadID, with: eventID),
      "\(url)\n\(url)", "inline \(url)", "\(url)&file=a%20b.pdf", "\(url)&file=%E2%80%AEtxt",
      "\(url)&file=..%2Fsecret", "\(url)&file=%00", "\(url)&from=other@example.org",
      "\(url)&messageId=abc", "\(url)&extra=x", "\(url)&file=%ZZ", "\(url)&file=",
      url.replacingOccurrences(
        of: GmailFixtures.siblingID, with: "12345678-1234-0000-1234-123456789012"),
      "\(url)&file=" + String(repeating: "x", count: 256),
      url + (1...9).map { "&file=\($0)" }.joined()
    ] {
      XCTAssertNil(ChatGmailAttachmentRequest(source: source, threadID: threadID, eventID: eventID))
    }
  }

  func testDisabledAndCancelledCardsCannotSubmit() async throws {
    let requests = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      XCTAssertEqual(request.httpMethod, "GET")
      XCTAssertEqual(request.url?.path, path)
      requests.withLock { $0 += 1 }
      return ChatHTTPResponse(body: addAccountResponse)
    }
    let connector = store(fixture)
    defer { connector.close() }
    let disabled = try makeCard(fixture, connector: connector, enabled: false)
    await disabled.approve(.ready)
    XCTAssertEqual(requests.withLock { $0 }, 0)
    let model = try makeCard(fixture, connector: connector)
    let access = try await model.graph.get(model.access).value
    model.cancel()
    await model.approve(access)
    XCTAssertEqual(try model.graph.get(model.phase), .closed)
    XCTAssertEqual(requests.withLock { $0 }, 1)
  }

  func testDecliningSharingBlocksReentrantTapsBeforeAnyProviderAction() async throws {
    let fixture = ChatHTTPFixture.api { _ in
      XCTFail("No provider or approval request after denial")
      throw URLError(.unsupportedURL)
    }
    let connector = store(fixture)
    defer { connector.close() }
    let model = try makeCard(fixture, connector: connector)
    var prompts = 0
    await model.approve(.ready) {
      prompts += 1
      await model.approve(.ready) {
        prompts += 1
        return true
      }
      return false
    }
    XCTAssertEqual(prompts, 1)
    XCTAssertNil(connector.active)
    XCTAssertEqual(try model.graph.get(model.phase), .review)
  }

  func testReadyDoubleTapUsesOnlyOneServerInputAndNeverSendsAComposerPrompt() async throws {
    let submitted = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      XCTAssertEqual(request.url?.path, path)
      if request.httpMethod == "GET" { return ChatHTTPResponse(body: ready) }
      let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      XCTAssertEqual(body, ["decision": "allow_once", "sourceUrl": url])
      submitted.withLock { $0 += 1 }
      return try ChatHTTPResponse(status: 201, json: ["threadId": threadID])
    }
    let connector = store(fixture)
    defer { connector.close() }
    var resumed = 0
    let model = try makeCard(fixture, connector: connector) { resumed += 1 }
    let access = try await model.graph.get(model.access).value
    let first = Task { await model.approve(access) }
    await model.approve(access)
    await first.value
    model.refresh()
    await model.approve(access)
    XCTAssertEqual(submitted.withLock { $0 }, 1)
    XCTAssertEqual(resumed, 1)
    XCTAssertEqual(try model.graph.get(model.phase), .submitted)
  }

  func testOnlyAnAuthenticatedMatchingReceiptResumesAfterReturningToTheApp() async throws {
    for outcome in OAuthOutcome.allCases {
      try await completeOAuth(outcome)
    }
  }

  private enum OAuthOutcome: CaseIterable, Sendable {
    case addAccount, staleGrant, dismissed, expired, wrongAccount, rejected, stillMissing, leftChat,
      disabled
  }

  private func completeOAuth(_ outcome: OAuthOutcome) async throws {
    let scheduled = expectation(description: "Waiting for the authorized Gmail account")
    let clock = ConnectorPollingClock(didSchedule: { _ in scheduled.fulfill() })
    let posts = Mutex<[String?]>([])
    let fixture = ChatHTTPFixture.api { request in
      let route = request.url?.path
      if route == path {
        if request.httpMethod == "GET" {
          return ChatHTTPResponse(
            body: outcome == .staleGrant
              ? ready : outcome == .addAccount ? addAccountResponse : reconnect)
        }
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body["sourceUrl"], url)
        XCTAssertEqual(body["decision"], "allow_once")
        let confirmed = body["authorizedConnectionId"]
        posts.withLock { $0.append(confirmed) }
        if confirmed == nil || outcome == .stillMissing { return ChatHTTPResponse(body: reconnect) }
        if outcome == .rejected {
          return ChatHTTPResponse(status: 409, errorCode: "CONFLICT", message: "Account mismatch")
        }
        return try ChatHTTPResponse(status: 201, json: ["threadId": threadID])
      }
      if route == "/api/chat-threads/\(threadID)/metadata" {
        return ChatHTTPResponse(body: GmailFixtures.metadata)
      }
      if route == "/api/connector-catalog/gmail" {
        return ChatHTTPResponse(body: GmailFixtures.catalog(grantKind: "auth-code", slug: "gmail"))
      }
      if route == "/api/connector-accounts/\(GmailFixtures.accountID)" {
        return ChatHTTPResponse(
          body: GmailFixtures.account().replacingOccurrences(of: "slack", with: "gmail"))
      }
      if route == "/api/connectors/gmail/oauth/start" {
        struct Start: Decodable {
          let authMethod: String
          let account: [String: String]
        }
        let start = try JSONDecoder().decode(Start.self, from: chatRequestBody(request))
        XCTAssertEqual(start.authMethod, "oauth")
        XCTAssertEqual(
          start.account,
          outcome == .addAccount
            ? ["intent": "add"] : ["intent": "reconnect", "connectionId": GmailFixtures.accountID])
        return try ChatHTTPResponse(json: [
          "authorizationUrl": "https://auth.example.invalid/start",
          "oauthAttemptId": GmailFixtures.attemptID
        ])
      }
      guard route == "/api/connector-accounts/oauth-completions/\(GmailFixtures.attemptID)" else {
        throw URLError(.unsupportedURL)
      }
      if outcome == .expired || outcome == .dismissed {
        return ChatHTTPResponse(
          status: outcome == .expired ? 410 : 404, errorCode: "EXPIRED", message: "No grant")
      }
      return try ChatHTTPResponse(json: [
        "connectionId": outcome == .wrongAccount ? GmailFixtures.siblingID : GmailFixtures.accountID
      ])
    }
    let connector = store(fixture, pollSleep: clock.sleep)
    defer { connector.close() }
    let model = try makeCard(fixture, connector: connector)
    let access = try await model.graph.get(model.access).value
    let task = Task { await model.approve(access) }
    let result = await XCTWaiter.fulfillment(of: [scheduled], timeout: 3)
    guard result == .completed else {
      model.deactivate()
      return XCTFail("OAuth did not start")
    }
    XCTAssertEqual(connector.active?.presentsForm, false)
    await model.approve(access)
    if outcome == .leftChat { model.deactivate() }
    if outcome == .disabled { model.interrupt() }
    connector.authorizationSceneChanged(isActive: false, isBackground: true)
    connector.authorizationSceneChanged(isActive: true, isBackground: false)
    connector.authorizationSceneChanged(isActive: true, isBackground: false)
    model.refresh()
    clock.advance(.seconds(2))
    await task.value
    let expected: [String?]
    switch outcome {
    case .addAccount, .rejected, .stillMissing: expected = [GmailFixtures.accountID]
    case .staleGrant: expected = [nil, GmailFixtures.accountID]
    case .dismissed, .expired, .wrongAccount, .leftChat, .disabled: expected = []
    }
    XCTAssertEqual(posts.withLock { $0 }, expected)
    if outcome == .wrongAccount || outcome == .rejected || outcome == .expired {
      XCTAssertEqual(try model.graph.get(model.phase), GmailAttachmentStore.Phase.unavailable)
    }
    XCTAssertEqual(
      try model.graph.get(model.phase) == .submitted,
      outcome == .addAccount || outcome == .staleGrant)
    XCTAssertNil(connector.active)
  }

  func testStaleCardCannotReauthorizeAfterSubmissionElsewhere() async throws {
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      XCTAssertEqual(request.url?.path, path)
      XCTAssertEqual(request.httpMethod, "GET")
      let initial = reads.withLock { value in
        value += 1
        return value == 1
      }
      return ChatHTTPResponse(body: initial ? addAccountResponse : #"{"kind":"submitted"}"#)
    }
    let connector = store(fixture)
    defer { connector.close() }
    let model = try makeCard(fixture, connector: connector)
    let access = try await model.graph.get(model.access).value
    await model.approve(access)
    await model.approve(access)
    XCTAssertEqual(try model.graph.get(model.phase), .submitted)
    XCTAssertEqual(reads.withLock { $0 }, 2)
    XCTAssertNil(connector.active)
  }

  func testUnconfirmedWriteRecoversFromReadbackWithoutARepeat() async throws {
    let writes = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      XCTAssertEqual(request.url?.path, path)
      if request.httpMethod == "GET" {
        return ChatHTTPResponse(body: writes.withLock { $0 > 0 } ? #"{"kind":"submitted"}"# : ready)
      }
      writes.withLock { $0 += 1 }
      return ChatHTTPResponse(status: 503, errorCode: "UNAVAILABLE", message: "Unknown")
    }
    let connector = store(fixture)
    defer { connector.close() }
    let model = try makeCard(fixture, connector: connector)
    await model.approve(.ready)
    XCTAssertEqual(try model.graph.get(model.phase), .unconfirmed)
    await model.approve(.ready)
    model.refresh()
    let access = try await model.graph.get(model.access).value
    XCTAssertEqual(access, .submitted)
    await model.approve(access)
    XCTAssertEqual(writes.withLock { $0 }, 1)
  }
}

import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class MailDraftCardTests: XCTestCase {
  private func setup(_ fixture: MailDraftHTTPFixture) -> (ConversationStore, MailDraftCardStore) {
    let conversation = fixture.http.approvalConversation(
      threadID: "63000000-0000-4000-8000-000000000002")
    conversation.approvals.activate()
    return (conversation, conversation.approvals.mailDraft(MailDraftHTTPFixture.id))
  }

  func testDraftTimeoutWaitsForExplicitReadRetry() async throws {
    let fixture = MailDraftHTTPFixture()
    fixture.state.withLock { $0.readStatus = 409 }
    let (conversation, card) = setup(fixture)
    defer { conversation.close() }
    await card.load()
    do {
      _ = try await card.read()
      XCTFail("Expected a draft read timeout")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 409)
      XCTAssertEqual(error.serverCode, "GMAIL_DRAFT_READ_TIMEOUT")
    }
    XCTAssertEqual(fixture.readCount, 1)
    fixture.state.withLock { $0.readStatus = 200 }
    await card.refresh()
    let recovered = try await card.read()
    XCTAssertEqual(recovered?.status, .draft)
    XCTAssertEqual(fixture.readCount, 2)
    XCTAssertTrue(fixture.writes.isEmpty)
  }

  func testExplicitSendPublishesTheProviderResultAndReadRefreshDoesNotResend() async throws {
    for status in ["queued", "sending", "sent", "deleted"] {
      let fixture = MailDraftHTTPFixture()
      fixture.state.withLock {
        $0.sendResult = status
        $0.provider = "outlook"
      }
      let (conversation, card) = setup(fixture)
      defer { conversation.close() }
      await card.send()
      let providerResult = try await card.read()
      let result = try XCTUnwrap(providerResult)
      XCTAssertEqual(result.status.rawValue, status)
      XCTAssertEqual(result.provider, "outlook")
      XCTAssertEqual(result.outlookWebLink?.host, "outlook.office.com")
      await card.send()
      await card.load()
      await card.refresh()
      let refreshedStatus = try await card.read()?.status.rawValue
      XCTAssertEqual(refreshedStatus, status)
      XCTAssertEqual(fixture.writes, ["POST"])
    }
  }

  func testUncertainSendSurvivesRowReuseAndCachePressureUntilReadOnlyReconciliation()
    async throws
  {
    let fixture = MailDraftHTTPFixture()
    fixture.state.withLock { $0.sendErrorOnce = 503 }
    let (conversation, initial) = setup(fixture)
    defer { conversation.close() }
    await initial.send()
    XCTAssertNotNil(initial.error)
    for _ in 0..<80 { _ = conversation.approvals.mailDraft(UUID().uuidString) }
    let reused = conversation.approvals.mailDraft(MailDraftHTTPFixture.id)
    await reused.load()
    await reused.send()
    XCTAssertTrue(reused.requiresReadback)
    XCTAssertEqual(fixture.writes, ["POST"])
    await reused.refresh()
    let reconciledStatus = try await reused.read()?.status
    XCTAssertEqual(reconciledStatus, .sent)
    await reused.send()
    XCTAssertEqual(fixture.writes, ["POST"])
  }

  func testProviderRejectionReconcilesWithGETAndRequiresANewExplicitSend() async throws {
    for status in [400, 409] {
      let fixture = MailDraftHTTPFixture()
      fixture.state.withLock {
        $0.sendErrorOnce = status
        $0.sendResult = status == 400 ? "draft" : "deleted"
      }
      let (conversation, card) = setup(fixture)
      defer { conversation.close() }
      await card.send()
      XCTAssertNotNil(card.error)
      let reconciledStatus = try await card.read()?.status.rawValue
      XCTAssertEqual(reconciledStatus, status == 400 ? "draft" : "deleted")
      XCTAssertEqual(fixture.writes, ["POST"])
      if status == 400 {
        fixture.state.withLock { $0.sendResult = "sent" }
        await card.send()
        let sentStatus = try await card.read()?.status
        XCTAssertEqual(sentStatus, .sent)
        XCTAssertEqual(fixture.writes, ["POST", "POST"])
      }
    }
  }

  func testDiscardReadbackFailureCanOnlyRetryTheRead() async throws {
    let fixture = MailDraftHTTPFixture()
    fixture.state.withLock { $0.readStatusAfterDelete = 503 }
    let (conversation, card) = setup(fixture)
    defer { conversation.close() }
    await card.discard()
    XCTAssertNotNil(card.error)
    await card.discard()
    fixture.state.withLock { $0.readStatus = 200 }
    await card.refresh()
    let discardedStatus = try await card.read()?.status
    XCTAssertEqual(discardedStatus, .deleted)
    await card.discard()
    XCTAssertEqual(fixture.writes, ["DELETE"])
  }

  func testConversationCloseCancelsOriginalSendAndRejectsAllFutureMailWork() async throws {
    let began = expectation(description: "Provider accepted Send")
    let cancelled = expectation(description: "Original Send HTTP cancelled")
    let gate = HTTPResponseGate()
    let fixture = MailDraftHTTPFixture { request, _ in
      if request.httpMethod == "POST" {
        await gate.wait(started: began, cancelled: cancelled)
      }
    }
    let (conversation, card) = setup(fixture)
    let sending = Task { await card.send() }
    addTeardownBlock { @MainActor in
      conversation.close()
      sending.cancel()
      gate.open()
      await sending.value
    }
    await fulfillment(of: [began], timeout: 3)
    conversation.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    await sending.value
    let count = fixture.state.withLock { $0.requests.count }
    for retired in [card, conversation.approvals.mailDraft(MailDraftHTTPFixture.id)] {
      await retired.send()
      await retired.discard()
      do {
        _ = try await retired.read()
        XCTFail("A closed conversation rejects future mail demand")
      } catch { XCTAssertTrue(error is CancellationError) }
    }
    XCTAssertEqual(fixture.state.withLock { $0.requests.count }, count)
    // HTTP cancellation cannot roll back an already accepted provider operation.
    let (reopened, fresh) = setup(fixture)
    defer { reopened.close() }
    let serverStatus = try await fresh.read()?.status
    XCTAssertEqual(serverStatus, .sent)
  }
}

private final class MailDraftHTTPFixture: Sendable {
  var readCount: Int {
    state.withLock { state in
      state.requests.filter { $0.httpMethod == "GET" && $0.url?.path == Self.path }.count
    }
  }

  var writes: [String] {
    state.withLock { $0.requests.compactMap(\.httpMethod).filter { $0 != "GET" } }
  }

  static let id = "63000000-0000-4000-8000-0000000000aa"
  static let path = "/api/mail/drafts/\(id)"
  struct State: Sendable {
    var subject = "Review this email"
    var status = "draft"
    var provider = "gmail"
    var readStatus = 200
    var readStatusAfterDelete = 200
    var sendResult = "sent"
    var sendErrorOnce: Int?
    var reconnect = false
    var requests: [URLRequest] = []
  }
  final class ServerState: Sendable {
    private let value = Mutex(State())
    func withLock<T>(_ action: (inout State) throws -> T) rethrows -> T {
      try value.withLock { try action(&$0) }
    }
  }
  let state: ServerState
  let http: ChatHTTPFixture

  init(
    beforeResponse: @escaping @Sendable (URLRequest, ChatHTTPResponse) async -> Void = { _, _ in }
  ) {
    let state = ServerState()
    self.state = state
    http = ChatHTTPFixture.api(
      handler: { request in
        let response = try state.withLock { value in
          // A lost receipt still counts as a write observed by the server.
          value.requests.append(request)
          if request.httpMethod == "GET", request.url?.path == Self.path {
            if value.readStatus == 409 {
              return ChatHTTPResponse(
                status: 409,
                body: """
                  {"error":{"code":"GMAIL_DRAFT_READ_TIMEOUT","message":"Timeout"}}
                  """)
            }
            guard value.readStatus == 200 else { throw URLError(.cannotConnectToHost) }
            return Self.draft(value)
          }
          if request.httpMethod == "POST", request.url?.path == Self.path + "/send" {
            value.status = value.sendResult
            if let status = value.sendErrorOnce {
              value.sendErrorOnce = nil
              if status == 503 { throw URLError(.networkConnectionLost) }
              return ChatHTTPResponse(
                status: status, errorCode: status == 400 ? "BAD_REQUEST" : "CONFLICT",
                message: "Mail request failed")
            }
            return Self.draft(value)
          }
          if request.httpMethod == "DELETE", request.url?.path == Self.path {
            value.status = "deleted"
            value.readStatus = value.readStatusAfterDelete
            return ChatHTTPResponse(status: 204, body: "")
          }
          if request.url?.path == "/api/v2/models" { return userModelsResponse() }
          throw URLError(.unsupportedURL)
        }
        await beforeResponse(request, response)
        return response
      })
  }

  private static func draft(_ state: State) -> ChatHTTPResponse {
    let hasDetails = !state.reconnect && state.status != "deleted"
    var draft: [String: Any] = [
      "version": 3, "provider": state.provider, "from": "sender@example.invalid",
      "to": !hasDetails ? [] : ["recipient@example.invalid"],
      "cc": [], "bcc": [], "references": [],
      "subject": state.subject,
      "body": hasDetails ? "An isolated email for review, never sent live." : "",
      "status": state.status, "detailAvailable": hasDetails,
      "accessStatus": state.reconnect ? "reconnect" : "ready",
      "attachments": hasDetails
        ? [["filename": "review.txt", "contentType": "text/plain", "size": 12]] : [],
      "createdAt": "2026-11-11T00:00:00Z", "updatedAt": "2026-11-11T00:00:00Z"
    ]
    if state.provider == "outlook" {
      draft["outlookMessageId"] = "test-provider-draft"
      draft["outlookConversationId"] = "test-provider-thread"
      draft["outlookWebLink"] = "https://outlook.office.com/mail/deeplink/compose/test-draft"
    } else {
      draft["gmailDraftId"] = "test-provider-draft"
      draft["gmailThreadId"] = "test-provider-thread"
      draft["gmailMessageId"] = "test-provider-message"
    }
    let data = try! JSONSerialization.data(withJSONObject: [
      "mailDraftId": id, "mailDraftUrl": "https://app.example.invalid/mail/drafts/\(id)",
      "mailDraft": draft
    ])
    return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
  }
}

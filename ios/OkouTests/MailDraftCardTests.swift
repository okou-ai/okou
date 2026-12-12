import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class MailDraftCardTests: XCTestCase {
  private func conversation(_ fixture: MailDraftHTTPFixture) -> ConversationStore {
    let sync = ChatSync(client: fixture.http.client)
    let commands = ChatCommands(client: fixture.http.client, sync: sync)
    let thread = ChatThread(
      id: "63000000-0000-4000-8000-000000000002",
      title: "Mail review",
      createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil)
    return ConversationStore(
      thread: thread, sync: sync, commands: commands, graph: makeTestWorkspaceGraph(),
      webURL: fixture.http.baseURL,
      messageMarkdown: MessageMarkdownCache(baseURL: fixture.http.baseURL),
      isVisible: { true }, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {})
  }

  private func setup(_ fixture: MailDraftHTTPFixture) -> (ConversationStore, MailDraftCardStore) {
    let conversation = conversation(fixture)
    conversation.approvals.activate()
    return (conversation, conversation.approvals.mailDraft(MailDraftHTTPFixture.id))
  }

  func testExplicitSendPublishesTheProviderResultAndReadRefreshDoesNotResend() async throws {
    for status in ["sending", "sent", "deleted"] {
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
      XCTAssertEqual(
        fixture.state.withLock { $0.requests.filter { $0.httpMethod == "POST" }.count }, 1)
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
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "POST" }.count }, 1)
    await reused.refresh()
    let reconciledStatus = try await reused.read()?.status
    XCTAssertEqual(reconciledStatus, .sent)
    await reused.send()
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "POST" }.count }, 1)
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
      XCTAssertEqual(
        fixture.state.withLock { $0.requests.filter { $0.httpMethod == "POST" }.count }, 1)
      if status == 400 {
        fixture.state.withLock { $0.sendResult = "sent" }
        await card.send()
        let sentStatus = try await card.read()?.status
        XCTAssertEqual(sentStatus, .sent)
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
    XCTAssertEqual(
      fixture.state.withLock { $0.requests.filter { $0.httpMethod == "DELETE" }.count }, 1)
  }

  func testConversationCloseCancelsOriginalSendAndRejectsAllFutureMailWork() async throws {
    let began = expectation(description: "Provider accepted Send")
    let cancelled = expectation(description: "Original Send HTTP cancelled")
    let gate = HTTPResponseGate()
    let fixture = MailDraftHTTPFixture { request, _ in
      if request.httpMethod == "POST" {
        await withTaskCancellationHandler {
          began.fulfill()
          await gate.wait()
        } onCancel: {
          cancelled.fulfill()
        }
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
    var emptyRecipients = false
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
      onHandledRequest: { request in
        state.withLock { $0.requests.append(request) }
      },
      handler: { request in
        let response = try state.withLock { value in
          if request.httpMethod == "GET", request.url?.path == Self.path {
            return value.readStatus == 200
              ? Self.draft(value) : Self.failure(value.readStatus)
          }
          if request.httpMethod == "POST", request.url?.path == Self.path + "/send" {
            value.status = value.sendResult
            if let status = value.sendErrorOnce {
              value.sendErrorOnce = nil
              return Self.failure(status)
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

  private static func failure(_ status: Int) -> ChatHTTPResponse {
    ChatHTTPResponse(status: status, body: "{\"error\":{\"message\":\"Mail request failed\"}}")
  }

  private static func draft(_ state: State) -> ChatHTTPResponse {
    let hasDetails = !state.reconnect && state.status != "deleted"
    var draft: [String: Any] = [
      "version": 3, "provider": state.provider, "from": "sender@example.invalid",
      "to": state.emptyRecipients || !hasDetails ? [] : ["recipient@example.invalid"],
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

import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatLinkNavigationTests: XCTestCase {
  func testRemoteBatchFromTheCLIOpensOnlyInItsOwnPreview() throws {
    let thread = UUID().uuidString
    var link = try XCTUnwrap(
      URLComponents(string: "https://pr-42-app.omby.ai/remote/permissions/batch"))
    let items = """
      [{"deviceId":"\(UUID())","service":"network","reason":"Preview","operations":["forward"]}]
      """
    link.queryItems = [
      URLQueryItem(name: "actionId", value: UUID().uuidString),
      URLQueryItem(name: "threadId", value: thread),
      URLQueryItem(name: "callbackPrompt", value: "Continue"),
      URLQueryItem(name: "items", value: items)
    ]
    let value = try XCTUnwrap(link.string)
    func approval(in preview: String) throws -> ChatRemoteDeviceApprovalAction? {
      let config = try AppConfiguration(environment: ["OKOU_PREVIEW_PR_NUMBER": preview])
      return ChatRemoteDeviceApprovalAction.parse(value, webURL: config.webURL, threadID: thread)
    }
    XCTAssertEqual(try approval(in: "42")?.batch?.items.count, 1)
    XCTAssertNil(try approval(in: "43"))
  }

  func testOnlyCanonicalChatLinksUseNativeNavigation() throws {
    let web = URL(string: "https://app.example.invalid")!
    let chat = web.appending(path: "chats/\(ChatLinkFixture.sourceID)")
    XCTAssertEqual(
      ChatLinkDestination(url: chat, webURL: web),
      ChatLinkDestination(threadID: ChatLinkFixture.sourceID))
    XCTAssertEqual(
      ChatLinkDestination(
        url: URL(string: chat.absoluteString + "#run-\(ChatLinkFixture.runID(1))")!, webURL: web),
      ChatLinkDestination(threadID: ChatLinkFixture.sourceID, runID: ChatLinkFixture.runID(1)))
    // External origins and external source links retain system handling.
    for link in [
      chat.absoluteString + "?tracking=foreign", chat.absoluteString + "#run-invalid",
      chat.absoluteString.replacingOccurrences(of: "https://", with: "https://user@"),
      "https://app.example.invalid.evil/chats/\(ChatLinkFixture.sourceID)",
      "https://app.example.invalid:8443/chats/\(ChatLinkFixture.sourceID)",
      "https://example.slack.com/archives/C1/p1"
    ] {
      XCTAssertNil(ChatLinkDestination(url: try XCTUnwrap(URL(string: link)), webURL: web))
    }
  }

  func testWorkflowSourceOpensWebAutomationSettingsOutsideNativeChatNavigation() throws {
    let web = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let message = ChatUserMessage(parts: [
      .init(
        type: "automation", workflowName: "Recurring source", workflowId: ChatLinkFixture.workflowID
      ),
      .init(type: "text", text: "Daily summary")
    ])
    let url = try XCTUnwrap(message.annotation?.sourceURL(webURL: web))
    XCTAssertEqual(
      url.absoluteString,
      "https://app.example.invalid/workflows/\(ChatLinkFixture.workflowID)/automations")
    XCTAssertNil(ChatLinkDestination(url: url, webURL: web))

    let legacy = ChatUserMessage.Part(type: "automation", workflowName: "Recurring source")
    XCTAssertNil(legacy.sourceURL(webURL: web))
  }

  func testChatAndRunLinksOpenNativeChatAndRestoreTheOriginalInput() async throws {
    let fixture = ChatLinkFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.refresh()
    store.selectChat(ChatLinkFixture.homeID)
    try XCTUnwrap(store.selectedConversation).draft = "Keep my unsent reply"

    let openedChat = await store.openChatLink(.init(threadID: ChatLinkFixture.sourceID))
    XCTAssertTrue(openedChat)
    XCTAssertEqual(store.selectedThreadID, ChatLinkFixture.sourceID)
    let source = try XCTUnwrap(store.selectedConversation)
    await source.refresh()
    XCTAssertFalse(source.visibleMessages.contains { $0.id == ChatLinkFixture.eventID(1) })

    let origin = try XCTUnwrap(URL(string: "https://source.example.invalid"))
    let address = try XCTUnwrap(
      URL(string: "\(origin)/chats/\(ChatLinkFixture.sourceID)#run-\(ChatLinkFixture.runID(1))"))
    let openedRun = await store.openChatLink(
      try XCTUnwrap(ChatLinkDestination(url: address, webURL: origin)))
    XCTAssertTrue(openedRun)
    let firstRun = try XCTUnwrap(store.selectedConversation)
    XCTAssertEqual(firstRun.readingPosition?.messageID, ChatLinkFixture.eventID(1))
    XCTAssertTrue(firstRun.visibleMessages.contains { $0.id == ChatLinkFixture.eventID(1) })
    // The detail view reveals the input from the scroll target in the session graph.
    let firstTarget = try firstRun.graph.get(firstRun.navigation)
    XCTAssertEqual(firstTarget.readingMessageID, ChatLinkFixture.eventID(1))
    XCTAssertEqual(firstTarget.request?.position.messageID, ChatLinkFixture.eventID(1))
    XCTAssertTrue(
      try firstRun.graph.get(firstRun.window).items.contains {
        $0.id == ChatLinkFixture.eventID(1)
      })
    firstRun.draft = "Draft in the source chat"

    // A second link in the current chat changes the reading target without losing the draft.
    let openedAnotherRun = await store.openChatLink(
      .init(threadID: ChatLinkFixture.sourceID, runID: ChatLinkFixture.runID(8)))
    XCTAssertTrue(openedAnotherRun)
    let nextRun = try XCTUnwrap(store.selectedConversation)
    XCTAssertEqual(nextRun.readingPosition?.messageID, ChatLinkFixture.eventID(22))
    XCTAssertTrue(nextRun.visibleMessages.contains { $0.id == ChatLinkFixture.eventID(22) })
    let nextTarget = try nextRun.graph.get(nextRun.navigation)
    XCTAssertEqual(nextTarget.request?.position.messageID, ChatLinkFixture.eventID(22))
    XCTAssertNotEqual(nextTarget.request, firstTarget.request)
    XCTAssertEqual(nextRun.draft, "Draft in the source chat")
    store.selectChat(ChatLinkFixture.homeID)
    XCTAssertEqual(store.selectedThreadID, ChatLinkFixture.homeID)
    XCTAssertEqual(store.selectedConversation?.draft, "Keep my unsent reply")
    XCTAssertTrue(fixture.requests.values.withLock { $0.allSatisfy { $0.hasPrefix("GET ") } })
  }

  func testLeavingOrClosingTheWorkspaceCancelsAPendingSourceNavigation() async throws {
    for close in [false, true] {
      let started = expectation(description: "Chat snapshot lookup started")
      let gate = HTTPResponseGate()
      let fixture = ChatLinkFixture(beforeSnapshot: {
        started.fulfill()
        await gate.wait()
      })
      let store = fixture.workspace()
      defer {
        let closing = store.close()
        gate.open()
        await closing.value
      }
      let opening = Task { await store.openChatLink(.init(threadID: ChatLinkFixture.sourceID)) }
      await fulfillment(of: [started], timeout: 2)
      var closing: Task<Void, Never>?
      if close {
        closing = store.close()
      } else {
        store.startNewChat()
      }
      gate.open()
      let opened = await opening.value
      await closing?.value
      XCTAssertFalse(opened)
      XCTAssertNil(store.selectedThreadID)
      XCTAssertNil(store.chatLinkError)
    }
  }
}

final class ChatLinkFixture: Sendable {
  static let homeID = "74000000-0000-4000-8000-000000000001"
  static let sourceID = "74000000-0000-4000-8000-000000000002"
  static let workflowID = "74000000-0000-4000-8000-000000000005"
  let requests = HistoryRequests()
  let http: ChatHTTPFixture

  init(beforeSnapshot: (@Sendable () async -> Void)? = nil) {
    let count = 60
    let requests = requests
    http = ChatHTTPFixture.api(
      onHandledRequest: { request in
        requests.values.withLock { $0.append("\(request.httpMethod!) \(request.url!.path)") }
      },
      handler: { request in
        guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
        let path = request.url?.path ?? ""
        if path == "/api/chat-threads/\(Self.sourceID)/event-rows" {
          let page = try requireChatEventRowsRequest(request, threadID: Self.sourceID) {
            $0 <= count ? Self.eventID($0) : nil
          }
          let end = min(count, page.after + page.limit)
          let rows = page.after < end ? ((page.after + 1)...end).map(Self.row) : []
          let id = try JSONEncoder().encodeString(end == 0 ? nil : Self.eventID(end))
          return ChatHTTPResponse(
            body: """
              {"rows":[\(rows.joined(separator: ","))],"cursor":{"lastEventId":\(id),"lastSeqId":\(end)},"hasMore":\(end < count)}
              """)
        }
        switch path {
        case "/api/v2/models", "/api/feature-switches/enabled":
          return try ModelHTTPFixtures.response(request)
        case "/api/chat-threads/snapshot":
          await beforeSnapshot?()
          let identities = [Self.homeID, Self.sourceID]
          let threads = identities.map { id in
            """
            {"id":"\(id)","title":"Source chat","pinnedAt":null,"renamedAt":null,"archived":false,"createdAt":"2026-10-20T00:00:00Z","updatedAt":"2026-10-20T00:00:00Z","sortAt":"2026-10-20T00:00:00Z"}
            """
          }.joined(separator: ",")
          return ChatHTTPResponse.threadSnapshot(
            archive: "{\"chatThreads\":[\(threads)]}")
        case "/api/chat-threads/events":
          return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
        case "/api/indicators":
          return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
        case "/api/chat-threads/\(Self.sourceID)/metadata":
          return ChatHTTPResponse.threadMetadata(id: Self.sourceID)
        case "/api/chat-threads/\(Self.sourceID)/event-snapshot":
          return missingHistorySnapshot()
        case "/api/chat-threads/\(Self.sourceID)":
          return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
        default: throw URLError(.unsupportedURL)
        }
      })
  }

  @MainActor
  func workspace() -> WorkspaceStore {
    WorkspaceStore(
      client: http.client, webURL: URL(string: "https://app.example.invalid")!,
      conversationLimit: 8)
  }

  static func eventID(_ sequence: Int) -> String {
    String(format: "75000000-0000-4000-8000-%012d", sequence)
  }

  static func runID(_ index: Int) -> String {
    String(format: "76000000-0000-4000-8000-%012d", index)
  }

  private static func row(_ sequence: Int) -> String {
    let index = (sequence - 1) / 3 + 1
    let type: String
    let payload: String
    switch sequence % 3 {
    case 1:
      type = sequence == 4 ? "input.automation" : "input.prompt"
      let source: String
      if sequence == 1 {
        source = """
          {"type":"chat_thread","threadId":"\(sourceID)","runId":"\(runID(8))","titleSnapshot":"Source round 8"},
          """
      } else if sequence == 4 {
        source = """
          {"type":"automation","workflowId":"\(workflowID)","workflowName":"Recurring source"},
          """
      } else {
        source = ""
      }
      payload =
        "{\"userMessage\":{\"version\":1,\"parts\":[\(source){\"type\":\"text\",\"text\":\"Question \(index)\"}]}}"
    case 2:
      type = "output.message"
      payload = "{\"content\":\"Answer \(index). Context from the earlier conversation.\"}"
    default:
      type = "run.completed"
      payload = "{}"
    }
    return """
      {"id":"\(eventID(sequence))","chatThreadId":"\(sourceID)","runId":"\(runID(index))","seqId":\(sequence),"createdAt":"2026-10-20T00:00:00Z","eventType":"\(type)","payload":\(payload)}
      """
  }
}

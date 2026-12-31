import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ConversationHandoffTests: XCTestCase {
  private typealias History = ConversationHistoryFixture
  private final class Links: Sendable {
    let writes = Mutex<[MessageJSON]>([])
    let loseConfirmation: Bool
    init(loseConfirmation: Bool = false) { self.loseConfirmation = loseConfirmation }

    func handle(_ request: URLRequest) throws -> ChatHTTPResponse {
      if matchesChatRequest(
        request, method: "POST",
        path: "/api/chat-threads/\(History.threadID)/shared-threads/visibility")
      {
        let record = try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request))
        writes.withLock { $0.append(record) }
        if loseConfirmation { throw URLError(.networkConnectionLost) }
        return try .init(json: ["id": try XCTUnwrap(record["id"]?.string)])
      }
      if let record = writes.withLock({ $0.first }), let id = record["id"]?.string,
        matchesChatRequest(request, method: "GET", path: "/api/shared-threads/\(id)/visibility")
      {
        return try .init(json: [
          "id": id, "audience": try XCTUnwrap(record["audience"]?.string),
          "revision": UUID().uuidString
        ])
      }
      throw URLError(.unsupportedURL)
    }
  }

  private func share(_ links: Links) async -> ConversationSharing {
    // A prompt with no run is still queued, so the sharing picker cannot select it.
    let turns = (1...4).map { index in
      let isPrompt = index.isMultiple(of: 2) == false
      let kind = isPrompt ? "input.prompt" : "output.message"
      let payload =
        isPrompt
        ? #"{"userMessage":{"version":1,"parts":[{"type":"text","text":"Question \#(index)"}]}}"#
        : #"{"content":"Answer \#(index)"}"#
      let runID = History.id(100 + (index - 1) / 2)
      return """
        {"id":"\(History.id(index))","seqId":\(index),"chatThreadId":"\(History.threadID)",
          "runId":"\(runID)","eventType":"\(kind)","createdAt":"2026-10-20T10:00:0\(index)Z",
          "payload":\(payload)}
        """
    }
    let chat = History(rows: turns, additional: { try links.handle($0) }).conversation()
    addTeardownBlock { @MainActor in chat.close() }
    await chat.refresh()
    chat.startSharing()
    return chat.sharing
  }

  func testPrivateShareKeepsReadingOrderAndOmitsUnselectedReplies() async throws {
    let server = Links()
    let sheet = await share(server)
    XCTAssertEqual(sheet.groups.count, 4)
    sheet.toggle(try XCTUnwrap(sheet.groups.last))
    sheet.toggle(try XCTUnwrap(sheet.groups.first))
    XCTAssertEqual(sheet.selectedIDs, [History.id(1), History.id(4)])
    sheet.audience = .private
    await sheet.create()?.value
    let body = try XCTUnwrap(server.writes.withLock { $0.first })
    XCTAssertEqual(body["eventIds"], .array([.string(History.id(1)), .string(History.id(4))]))
    XCTAssertEqual(body["audience"], .string("private"))
    XCTAssertEqual(sheet.link?.lastPathComponent, body["id"]?.string)
    XCTAssertNil(sheet.create())
  }

  func testClosingAndReopeningShareCannotCarryOverTheFirstSelection() async throws {
    let server = Links()
    let sheet = await share(server)
    sheet.toggle(try XCTUnwrap(sheet.groups.first))
    XCTAssertEqual(sheet.selectedCount, 1)
    sheet.audience = .private
    sheet.cancel()
    sheet.start()
    XCTAssertEqual(sheet.audience, .public)
    XCTAssertTrue(sheet.selectedIDs.isEmpty)
    XCTAssertNil(sheet.create())
    XCTAssertTrue(server.writes.withLock { $0.isEmpty })
  }

  func testLostShareResponseIsRecoveredByLookingUpTheExistingLink() async throws {
    let server = Links(loseConfirmation: true)
    let sheet = await share(server)
    sheet.audience = .organization
    sheet.toggle(try XCTUnwrap(sheet.groups.last))
    await sheet.create()?.value
    XCTAssertNotNil(sheet.error)
    XCTAssertNil(sheet.link)
    await sheet.create()?.value
    let writes = server.writes.withLock { $0 }
    XCTAssertEqual(writes.count, 1)
    XCTAssertEqual(sheet.visibility?.audience, .organization)
    XCTAssertEqual(try XCTUnwrap(sheet.link).lastPathComponent, writes.first?["id"]?.string)
  }

  func testActivityStatusUsesTheChatLanguageBeforeAndAfterHandoff() async throws {
    let english = Locale(identifier: "en")
    let chinese = Locale(identifier: "zh-Hans")
    XCTAssertEqual(
      ConversationFooterView.statusText(.queued, summary: nil, locale: english),
      "Waiting in queue…")
    XCTAssertEqual(
      ConversationFooterView.statusText(.running, summary: nil, locale: english), "Thinking…")
    XCTAssertEqual(
      ConversationFooterView.statusText(.running, summary: nil, locale: chinese), "正在思考…")

    let chat = History(count: 0).conversation()
    defer { chat.close() }
    let activity = chat.activitySummary
    activity.demand(History.id(1))
    let batch = try await activity.store.get(activity.value).value
    let phrase = activity.text(in: batch)
    XCTAssertEqual(
      ConversationFooterView.statusText(.running, summary: phrase, locale: chinese), "正在思考…")
  }

  func testOnlyRunningActivityShowsTheOriginalSummary() {
    let chinese = Locale(identifier: "zh-Hans")
    let phrase = "Thinking…"
    XCTAssertEqual(
      ConversationFooterView.statusText(.queued, summary: phrase, locale: chinese), "排队中…")
    XCTAssertEqual(
      ConversationFooterView.statusText(.running, summary: phrase, locale: chinese), phrase)
  }

  func testReplyAvatarSwitchKeepsTheDatedAnswerInHistoryAndShareSelection() async throws {
    for hide in [false, true] {
      let service = ForkFixture(enabledSwitches: hide ? ["hideChatReplyAvatar"] : [])
      let app = try await service.workspace(owner: self)
      await app.modelStore.load()
      let chat = try XCTUnwrap(app.selectedConversation)
      let answer = try XCTUnwrap(chat.messages.first)
      func projection() -> ConversationRowProjection {
        ConversationRowProjection(
          conversation: chat, transcript: chat.currentTranscript, window: chat.currentWindow,
          isSending: chat.currentDelivery.isSending, models: chat.modelSelection?.presentation,
          timeline: ConversationTimeline(now: answer.createdAt.addingTimeInterval(172_800)))
      }
      let rows = projection().rows
      XCTAssertTrue(rows.contains { $0.message?.id == answer.id })
      XCTAssertEqual(rows.contains(where: \.showsAvatar), !hide)
      XCTAssertEqual(rows.contains(where: \.animatesAvatar), !hide)
      XCTAssertTrue(
        rows.contains { row in
          if case .dateDivider = row.content { return true }
          return false
        })
      chat.startSharing()
      let choice = try XCTUnwrap(projection().rows.first { $0.isShareSelection })
      XCTAssertEqual(choice.message?.id, answer.id)
      XCTAssertEqual(choice.showsAvatar, !hide)
    }
  }

  private func branch(_ root: WorkspaceStore) throws -> ChatForkStore {
    let source = try XCTUnwrap(root.selectedConversation)
    let answer = try XCTUnwrap(source.messages.first)
    let range = (answer.text as NSString).range(of: "🌷 passage")
    let quote = try XCTUnwrap(ChatFeedbackSelection(message: answer, range: range))
    root.startFork(quote, from: source)
    return try XCTUnwrap(root.fork)
  }

  func testDismissingAnUnsentBranchLeavesTheSourceConversationSelected() async throws {
    let service = ForkFixture()
    let app = try await service.workspace(owner: self)
    let source = try XCTUnwrap(app.selectedConversation)
    let draft = try branch(app)
    XCTAssertEqual(draft.composer.editorBlocks.first(where: \.isFeedback)?.quote, "🌷 passage")
    app.dismissFork()
    XCTAssertNil(app.fork)
    XCTAssertTrue(app.selectedConversation === source)
    XCTAssertTrue(service.writes.value.withLock { $0.creations.isEmpty && $0.messages.isEmpty })
  }

  func testForkRequiresDiscardConfirmationUntilTheQuoteNoteIsCleared() async throws {
    let app = try await ForkFixture().workspace(owner: self)
    let fork = try branch(app)
    let quote = try XCTUnwrap(fork.composer.editorBlocks.first(where: \.isFeedback))
    XCTAssertFalse(fork.hasEdits)

    fork.composer.editBlock(quote.id, text: "Which flowers?")
    XCTAssertTrue(fork.hasEdits)

    // Keep editing leaves the sheet open without invoking dismissFork().
    let kept = try XCTUnwrap(app.fork?.composer.editorBlocks.first(where: \.isFeedback))
    XCTAssertEqual(kept.quote, "🌷 passage")
    XCTAssertEqual(kept.content.text, "Which flowers?")
    fork.composer.editBlock(kept.id, text: "")
    XCTAssertFalse(fork.hasEdits)
  }

  func testForkProtectsAReferenceOnlyNoteEvenAfterRemovingTheQuote() async throws {
    let app = try await ForkFixture().workspace(owner: self)
    let fork = try branch(app)
    let quote = try XCTUnwrap(fork.composer.editorBlocks.first(where: \.isFeedback))
    let reference = ComposerMentionSuggestion(
      referenceID: History.threadID, title: "History", kind: .chat)
    fork.composer.editBlock(quote.id, document: ChatDraftDocument(parts: [reference.part]))
    XCTAssertTrue(fork.hasEdits)

    fork.composer.removeFeedback(quote.id)
    XCTAssertTrue(fork.hasEdits)
  }

  func testRemovingTheQuoteMakesTheNewMessageIndependentOfTheSourceRun() async throws {
    let service = ForkFixture()
    let app = try await service.workspace(owner: self)
    let fork = try branch(app)
    let quote = try XCTUnwrap(fork.composer.editorBlocks.first(where: \.isFeedback))
    fork.composer.removeFeedback(quote.id)
    fork.composer.text = "Start over"
    let accepted = await fork.send()
    XCTAssertTrue(accepted)
    let bytes = try XCTUnwrap(service.writes.value.withLock { $0.messages.first })
    let message = try JSONDecoder().decode(MessageJSON.self, from: bytes)
    XCTAssertNil(message["sourceRunId"])
    XCTAssertEqual(message["prompt"], .string("Start over"))
  }

  func testRetryingTheForkKeepsTheOriginalProjectAndCreatesOneThread() async throws {
    let project = UUID().uuidString.lowercased()
    let service = ForkFixture(firstSendStatus: 503, projectID: project)
    let app = try await service.workspace(owner: self)
    let fork = try branch(app)
    let note = try XCTUnwrap(fork.composer.editorBlocks.first(where: \.isFeedback))
    fork.composer.editBlock(note.id, text: "Which flowers?")
    let sent = await fork.send()
    XCTAssertFalse(sent)
    XCTAssertNotNil(fork.error)
    let accepted = await fork.send()
    XCTAssertTrue(accepted)
    let writes = service.writes.value.withLock { $0 }
    XCTAssertEqual(writes.creations.count, 1)
    let created = try JSONDecoder().decode(
      ForkFixture.Create.self, from: XCTUnwrap(writes.creations.first))
    XCTAssertEqual(created.projectId, project)
    XCTAssertEqual(app.selectedConversation?.thread.id, History.threadID)
    let open = try XCTUnwrap(app.threadFeedback)
    XCTAssertEqual(open.threadID, created.clientThreadId)
    await app.navigationActions.performThreadFeedback(open.id)
    XCTAssertEqual(app.selectedConversation?.thread.id, created.clientThreadId)
    let messages = try writes.messages.map { try JSONDecoder().decode(MessageJSON.self, from: $0) }
    XCTAssertEqual(messages.count, 2)
    for message in messages {
      XCTAssertNil(message["cloudBrowserEnabled"])
      XCTAssertNil(message["computerUseHostId"])
    }
    XCTAssertEqual(messages.first?["sourceRunId"], .string(ForkFixture.runID))
    let identity = try XCTUnwrap(messages.first?["clientEventId"]?.string)
    XCTAssertEqual(messages.last?["clientEventId"], .string(identity))
  }
}

private final class ForkFixture: Sendable {
  static let runID = "91000000-0000-4000-8000-000000000001"
  struct Writes: Sendable {
    var creations: [Data] = []
    var messages: [Data] = []
    var threadID = ""
  }
  let writes = ForkWrites()
  let history: ConversationHistoryFixture

  init(
    firstSendStatus: Int? = nil, projectID: String? = nil, enabledSwitches: [String] = []
  ) {
    let writes = writes
    history = ConversationHistoryFixture(
      rows: [
        """
        {"id":"\(ConversationHistoryFixture.id(1))","chatThreadId":"\(ConversationHistoryFixture.threadID)","runId":"\(Self.runID)","seqId":1,"eventType":"output.message","createdAt":"2026-10-20T10:00:00Z","payload":{"content":"Prefix selected 🌷 passage. Suffix."}}
        """
      ],
      send: { request in
        try requireChatEventTarget(request, threadID: writes.value.withLock { $0.threadID })
        let count = writes.value.withLock { state in
          state.messages.append(chatRequestBody(request))
          return state.messages.count
        }
        if let firstSendStatus, count == 1 {
          return ChatHTTPResponse(
            status: firstSendStatus, errorCode: "EVENT_DELIVERY_UNAVAILABLE",
            message: "Delivery unavailable")
        }
        return ChatHTTPResponse(
          status: 201, body: "{\"threadId\":\"\(writes.value.withLock { $0.threadID })\"}")
      },
      threadSnapshot: { _ in
        let project = projectID.map { "\"\($0)\"" } ?? "null"
        return ChatHTTPResponse.threadSnapshot(
          archive: """
            {"chatThreads":[{"id":"\(ConversationHistoryFixture.threadID)","title":"History","projectId":\(project),"createdAt":"2026-10-20T00:00:00Z","updatedAt":"2026-10-20T00:00:00Z","sortAt":"2026-10-20T00:00:00Z","pinnedAt":null,"renamedAt":null,"archived":false}]}
            """, cursor: ("60000000-0000-4000-8000-000000000090", 1))
      },
      additional: { request in
        let path = request.url?.path ?? ""
        let createdThreadID = writes.value.withLock { $0.threadID }
        switch (request.httpMethod, path) {
        case ("GET", "/api/feature-switches/enabled"):
          return try ChatHTTPResponse(json: [
            "enabled": enabledSwitches
          ])
        case ("GET", "/api/indicators"):
          return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
        case ("GET", "/api/v2/models"):
          return userModelsResponse()
        case ("POST", "/api/chat-threads"):
          let data = chatRequestBody(request)
          let input = try JSONDecoder().decode(Create.self, from: data)
          writes.value.withLock {
            $0.creations.append(data)
            $0.threadID = input.clientThreadId
          }
          return try ChatHTTPResponse.createdThread(
            id: input.clientThreadId, createdAt: "2026-10-20T10:00:00Z")
        case ("GET", "/api/chat-threads/\(createdThreadID)") where !createdThreadID.isEmpty:
          return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
        case ("GET", "/api/chat-threads/\(createdThreadID)/event-snapshot")
        where !createdThreadID.isEmpty:
          return missingHistorySnapshot()
        case ("GET", "/api/chat-threads/\(createdThreadID)/event-rows")
        where !createdThreadID.isEmpty:
          return try chatEventRowsResponse(request, threadID: createdThreadID, rows: [])
        case ("GET", "/api/chat-threads/\(createdThreadID)/metadata") where !createdThreadID.isEmpty:
          return ChatHTTPResponse.threadMetadata(id: writes.value.withLock { $0.threadID })
        default: throw URLError(.unsupportedURL)
        }
      })
  }

  @MainActor
  func workspace(owner: XCTestCase) async throws -> WorkspaceStore {
    let workspace = history.http.workspace()
    owner.addTeardownBlock { @MainActor in await workspace.close().value }
    await workspace.prepareWorkspaceComposer()
    await workspace.list.refresh()
    workspace.selectChat(ConversationHistoryFixture.threadID)
    let conversation = try XCTUnwrap(workspace.selectedConversation)
    await conversation.refresh()
    return workspace
  }

  struct Create: Decodable {
    let clientThreadId: String
    let projectId: String?
  }
}

private final class ForkWrites: Sendable {
  let value = Mutex(ForkFixture.Writes())
}

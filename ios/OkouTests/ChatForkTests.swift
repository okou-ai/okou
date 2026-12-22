import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatForkTests: XCTestCase {
  func testForkCarriesTheSelectedSourceAndProjectAcrossAnUncertainDelivery() async throws {
    for retry in [false, true] {
      let project = retry ? "91000000-0000-4000-8000-000000000002" : nil
      let fixture = ForkFixture(firstSendStatus: retry ? 503 : nil, projectID: project)
      let workspace = try await fixture.workspace(owner: self)
      let source = try XCTUnwrap(workspace.selectedConversation)
      XCTAssertEqual(source.thread.projectId, project)
      source.draft = "Keep the current chat draft"
      workspace.newChatDraft = "Keep the next chat draft"
      let message = try XCTUnwrap(source.messages.first)
      let selection = try XCTUnwrap(
        ChatFeedbackSelection(
          message: message,
          range: (message.text as NSString).range(of: "selected 🌷 passage")))
      workspace.startFork(selection, from: source)
      let fork = try XCTUnwrap(workspace.fork)
      let presentation = workspace.navigationActions.forkValue
      XCTAssertTrue(try workspace.graph.get(presentation) === fork)
      let sheet = try workspace.graph.watch(presentation) {
        if workspace.fork == nil {
          XCTAssertEqual(workspace.threadFeedback?.actionTitle, "Open")
        }
      }
      defer { try! sheet.cancel() }
      XCTAssertNotNil(fork.composer.voice)
      let note = try XCTUnwrap(fork.composer.editorBlocks.first(where: \.isFeedback))
      let question = "Explain the risks in https://example.invalid/report"
      fork.composer.editBlock(note.id, text: question)
      if retry {
        let accepted = await fork.send()
        XCTAssertFalse(accepted)
        XCTAssertNotNil(workspace.fork)
        XCTAssertNotNil(fork.error)
        XCTAssertTrue(fork.composer.document.hasFeedback)
      }
      let accepted = await fork.send()
      XCTAssertTrue(accepted)
      XCTAssertNil(workspace.fork)
      XCTAssertNil(try workspace.graph.get(presentation))
      XCTAssertEqual(workspace.selectedThreadID, source.thread.id)
      XCTAssertEqual(source.draft, "Keep the current chat draft")
      XCTAssertEqual(workspace.newChatDraft, "Keep the next chat draft")
      let writes = fixture.writes.value.withLock { $0 }
      XCTAssertEqual(writes.creations.count, 1)
      let created = try JSONDecoder().decode(
        ForkFixture.Create.self, from: XCTUnwrap(writes.creations.first))
      XCTAssertEqual(created.projectId, project)
      XCTAssertNotEqual(created.clientThreadId, source.thread.id)
      let attempts = try writes.messages.map { try JSONDecoder().decode(ForkSend.self, from: $0) }
      let sent = try XCTUnwrap(attempts.first)
      XCTAssertEqual(attempts, Array(repeating: sent, count: retry ? 2 : 1))
      XCTAssertEqual(sent.threadId, created.clientThreadId)
      XCTAssertEqual(sent.sourceRunId, ForkFixture.runID)
      let feedback = try XCTUnwrap(
        sent.userMessage.parts.first { $0["type"]?.string == "feedback" })
      XCTAssertEqual(feedback["quote"]?.string, selection.quote)
      XCTAssertEqual(feedback["eventId"]?.string, message.id)
      XCTAssertEqual(feedback["range"], selection.part["range"])
      XCTAssertEqual(
        feedback["note"],
        .array([.object(["type": .string("text"), "text": .string(question)])]))
      let success = try XCTUnwrap(workspace.threadFeedback)
      XCTAssertEqual(success.actionTitle, "Open")
      await success.action()
      XCTAssertEqual(workspace.selectedThreadID, sent.threadId)
    }
  }

  private struct ForkSend: Decodable, Equatable {
    let threadId: String
    let clientEventId: String
    let sourceRunId: String?
    let userMessage: ChatDraftDocument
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
    firstSendStatus: Int? = nil, projectID: String? = nil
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
            "enabled": [String]()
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
          return ChatHTTPResponse(
            status: 201,
            body: "{\"id\":\"\(input.clientThreadId)\",\"createdAt\":\"2026-10-20T10:00:00Z\"}")
        case ("GET", "/api/chat-threads/\(createdThreadID)") where !createdThreadID.isEmpty:
          return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
        case ("GET", "/api/chat-threads/\(createdThreadID)/event-snapshot")
        where !createdThreadID.isEmpty:
          return missingHistorySnapshot()
        case ("GET", "/api/chat-threads/\(createdThreadID)/event-rows")
        where !createdThreadID.isEmpty:
          return try chatEventRowsResponse(request, threadID: createdThreadID, rows: [])
        case ("GET", "/api/chat-threads/\(createdThreadID)/metadata") where !createdThreadID.isEmpty:
          return ChatHTTPResponse(
            body:
              "{\"id\":\"\(writes.value.withLock { $0.threadID })\",\"computerUseHostId\":null,\"cloudBrowserEnabled\":false}"
          )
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

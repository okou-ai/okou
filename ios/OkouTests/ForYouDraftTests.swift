import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ForYouDraftTests: XCTestCase {
  func testChoosingASourcedOptionPreservesTheForwardedRunWhenTheDraftSyncsAndSends() async throws {
    let threadID = AttachmentFlowFixture.threadID
    let cardID = "74000000-0000-4000-8000-000000000003"
    let source = MessageJSON.object([
      "type": .string("source"), "kind": .string("slack"),
      "href": .string("https://slack.example.invalid/archives/report")
    ])
    let recommendation = MessageJSON.object([
      "type": .string("text"), "text": .string("Summarize the report")
    ])
    let suggestion = ComposerDraft(document: ChatDraftDocument(parts: [recommendation, source]))
    let suggestionJSON = try JSONEncoder().encodeString(suggestion)
    let consumed = Mutex<MessageJSON?>(nil)
    let fixture = makeFixture(cardID: cardID, suggestionJSON: suggestionJSON) { receipt in
      consumed.withLock { $0 = receipt }
    }

    let original = destinationDraft()
    let target = ChatDraftTarget.thread(threadID)
    let repository = ChatDraftRepository(client: fixture.http.client)
    try await repository.save(original, to: target)

    let directory = CacheTestDirectory(owner: self)
    let scope = ChatCacheScope(
      apiBaseURL: fixture.http.baseURL, userID: ChatHTTPFixture.userID,
      workspaceID: ChatHTTPFixture.workspaceID)
    let store = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL,
      draftStorage: ChatDraftStorage(scope: scope, directory: directory.url))
    addTeardownBlock { @MainActor in
      await store.close().value
      withExtendedLifetime(fixture) {}
    }
    store.setPhase(.active)
    await store.forYou.beginVisit()
    let card = try XCTUnwrap(store.forYou.current)
    guard case .suggestion(let offered) = card.content else {
      return XCTFail("Expected the preset option")
    }
    let option = try XCTUnwrap(offered.options.first)
    let opened = await store.forYou.choose(card, option: option)
    XCTAssertTrue(opened)
    XCTAssertNil(store.forYou.current)
    XCTAssertEqual(consumed.withLock { $0?["optionId"]?.string }, option.id)

    let conversation = try XCTUnwrap(store.selectedConversation)
    await conversation.composer.synchronize()
    let saved = try await repository.load(target)
    XCTAssertEqual(saved.draftAttachments, original.draftAttachments)
    let document = try XCTUnwrap(saved.draftUserMessage)
    let contextPart = try XCTUnwrap(
      document.parts.first(where: { $0["type"]?.string == "additional_info" }))
    let context = try XCTUnwrap(contextPart["text"]?.string)
    let prefix = "Suggested action source context: "
    XCTAssertTrue(context.hasPrefix(prefix))
    XCTAssertEqual(
      try JSONDecoder().decode(MessageJSON.self, from: Data(context.dropFirst(prefix.count).utf8)),
      source)
    let separator = MessageJSON.object(["type": .string("text"), "text": .string("\n\n")])
    let originalParts = try XCTUnwrap(original.draftUserMessage?.parts)
    XCTAssertEqual(document.parts, [recommendation, contextPart, separator] + originalParts)

    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.attachmentDraft.isReady
    }
    await conversation.send()
    let accepted = try XCTUnwrap(fixture.state.value.withLock { $0.accepted.last?.body })
    let sent = try JSONDecoder().decode(SentMessage.self, from: accepted)
    XCTAssertEqual(sent.threadId, threadID)
    XCTAssertEqual(sent.userMessage, document)
  }

  func testSuggestionKeepsItsSourceWhenTheOriginalDraftHasAChatMention() async throws {
    let mention = MessageJSON.object([
      "type": .string("chat_thread"), "threadId": .string(storeThreadID),
      "titleSnapshot": .string("Reference chat")
    ])
    let original = ComposerDraft(
      document: ChatDraftDocument(parts: [
        .object(["type": .string("text"), "text": .string("Keep my note")]), mention
      ]))
    let server = DraftServer(remote: original)
    let composer = server.composer(storage: server.storage(), target: .thread(draftThreadID))
    defer { composer.close() }
    let source = MessageJSON.object([
      "type": .string("automation"), "workflowName": .string("Daily check")
    ])
    let suggestion = ComposerDraft(
      document: ChatDraftDocument(parts: [
        source, .object(["type": .string("text"), "text": .string("Suggested step")])
      ]))
    try await composer.prependSuggestion(suggestion)
    await composer.synchronize()
    let saved = try await ChatDraftRepository(client: server.http.client).load(
      .thread(draftThreadID))
    XCTAssertEqual(saved.draftUserMessage?.text, "Suggested step\n\nKeep my note")
    XCTAssertEqual(saved.draftUserMessage?.parts.first, source)
    XCTAssertEqual(saved.draftUserMessage?.parts.last, mention)
  }

  private func makeFixture(
    cardID: String, suggestionJSON: String, didConsume: @escaping @Sendable (MessageJSON) -> Void
  ) -> AttachmentFlowFixture {
    let threadID = AttachmentFlowFixture.threadID
    return AttachmentFlowFixture(
      threadList: { request in
        switch request.url?.path {
        case "/api/chat-threads/snapshot":
          return threadSnapshot(title: "Destination chat", threadIDs: [threadID])
        case "/api/chat-threads/events":
          return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
        case "/api/indicators":
          return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
        default: throw URLError(.unsupportedURL)
        }
      },
      feed: { request in
        if request.httpMethod == "GET", request.url?.path == "/api/feed/summary" {
          return ChatHTTPResponse(body: #"{"hasUnread":false}"#)
        }
        let isConsume = request.httpMethod == "POST"
        let card = """
          {"id":"\(cardID)","type":"suggestion","priority":0,
            "createdAt":"\(storeDate)","updatedAt":"\(storeDate)","expiresAt":"2026-12-07T08:00:00Z",
            "consumeToken":"\(String(repeating: "a", count: 64))",
            "state":{"status":"\(isConsume ? "consumed" : "active")",
              "selectedOptionId":\(isConsume ? #""summarize""# : "null"),"feedbacks":[]},
            "content":{"title":"Report ready","rationale":"There is a new report",
              "options":[{"id":"summarize","label":"Summarize","description":"Read the report",
                "threadId":"\(threadID)","draft":\(suggestionJSON)}],
              "customOption":{"id":"custom","threadId":null,"draft":{"draftUserMessage":{"version":1,"parts":[
                {"type":"feedback","quote":"There is a new report","note":[]}]},"draftAttachments":null}}}}
          """
        switch (request.httpMethod, request.url?.path) {
        case ("GET", "/api/feed/items"):
          return ChatHTTPResponse(body: #"{"items":["# + card + "]}")
        case ("POST", "/api/feed/items/\(cardID)/suggestion/consume"):
          didConsume(try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request)))
          return ChatHTTPResponse(body: card)
        default: throw URLError(.unsupportedURL)
        }
      })
  }

  private func destinationDraft() -> ComposerDraft {
    let fileURL = "https://files.example.invalid/notes.txt"
    let file = ChatAttachment(
      id: AttachmentFlowFixture.fileID, filename: "notes.txt", contentType: "text/plain",
      size: 5, url: fileURL)
    return ComposerDraft(
      document: ChatDraftDocument(parts: [
        .object(["type": .string("text"), "text": .string("Keep my note")]),
        .object([
          "type": .string("chat_thread"), "threadId": .string(ChatLinkFixture.sourceID),
          "runId": .string(storeRunID), "titleSnapshot": .string("Forwarded run")
        ]),
        .object([
          "type": .string("chat_thread"), "threadId": .string(ChatLinkFixture.homeID),
          "titleSnapshot": .string("Reference chat")
        ]),
        .object([
          "type": .string("file"), "fileId": .string(file.id),
          "filenameSnapshot": .string(file.filename), "contentType": .string(file.contentType)
        ])
      ]), attachments: [.init(attachment: file, url: fileURL)])
  }

  private struct SentMessage: Decodable {
    let threadId: String
    let userMessage: ChatDraftDocument
  }
}

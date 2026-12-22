import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

final class ChatDraftTests: XCTestCase {
  func testAtomicStorageReopensAndIsolatesOriginUserOrganizationAndThread() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let origin = URL(string: "https://\(UUID().uuidString).example.invalid")!
    let scope = ChatCacheScope(apiBaseURL: origin, userID: "user", workspaceID: "org")
    var document = ChatDraftDocument()
    document.replaceText("Restored after restart")
    let message = ChatMessage(
      id: "assistant-event", role: .assistant, text: "🌷 Selected passage", createdAt: Date(),
      isQueued: false, isError: false)
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: (message.text as NSString).range(of: "Selected passage")))
    document.parts.append(selection.part)
    let draft = ComposerDraft(document: document)
    let workspace = ChatDraftTarget.workspace
    let thread = ChatDraftTarget.thread("thread")
    try ChatDraftStorage(scope: scope, directory: directory).save(draft, key: workspace.key)
    let reopened = ChatDraftStorage(scope: scope, directory: directory)
    XCTAssertEqual(try reopened.load(workspace.key, as: ComposerDraft.self), draft)
    XCTAssertNil(try reopened.load(thread.key, as: ComposerDraft.self))
    for other in [
      ChatCacheScope(apiBaseURL: origin, userID: "other", workspaceID: "org"),
      ChatCacheScope(apiBaseURL: origin, userID: "user", workspaceID: "other"),
      ChatCacheScope(
        apiBaseURL: URL(string: "https://other.example.invalid")!, userID: "user",
        workspaceID: "org")
    ] {
      XCTAssertNil(
        try ChatDraftStorage(scope: other, directory: directory).load(
          workspace.key, as: ComposerDraft.self))
    }
    try reopened.save(draft, key: thread.key)
    try reopened.save(ComposerDraft(), key: workspace.key)
    let verified = ChatDraftStorage(scope: scope, directory: directory)
    XCTAssertEqual(try verified.load(thread.key, as: ComposerDraft.self), draft)
    XCTAssertEqual(try reopened.load(workspace.key, as: ComposerDraft.self), ComposerDraft())
  }

  func testTruncatedRemoteDraftIsNotAnInstructionToClearLocalInput() async throws {
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "GET", path: "/api/chat-drafts/composer") else {
        throw URLError(.unsupportedURL)
      }
      return ChatHTTPResponse(body: #"{"draftUserMessage":null}"#)
    }
    do {
      _ = try await ChatDraftRepository(client: fixture.client).load(.workspace)
      XCTFail("An incomplete response cannot substitute for an empty draft")
    } catch APIClientError.incompatibleData {}
  }

  func testOnlyCanonicalThreadDraftMissesRetireTheParent() async throws {
    let threadID = UUID().uuidString
    let code = Mutex("CHAT_THREAD_NOT_FOUND")
    let fixture = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/chat-drafts/composer"),
        ("GET", "/api/chat-threads/\(threadID)/composer-draft"),
        ("PATCH", "/api/chat-threads/\(threadID)/composer-draft"):
        break
      default: throw URLError(.unsupportedURL)
      }
      let current = code.withLock { $0 }
      return ChatHTTPResponse(
        status: 404, body: #"{"error":{"code":"\#(current)","message":"Missing"}}"#)
    }
    let repository = ChatDraftRepository(client: fixture.client)
    do {
      _ = try await repository.load(.thread(threadID))
      XCTFail("Reading a draft must report the missing parent")
    } catch let error as UnavailableChatThread { XCTAssertEqual(error.id, threadID) }
    do {
      try await repository.save(ComposerDraft(), to: .thread(threadID))
      XCTFail("Saving or clearing must report the missing parent")
    } catch let error as UnavailableChatThread { XCTAssertEqual(error.id, threadID) }
    do {
      _ = try await repository.load(.workspace)
      XCTFail("The workspace draft request must fail independently")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 404) }
    code.withLock { $0 = "NOT_FOUND" }
    do {
      _ = try await repository.load(.thread(threadID))
      XCTFail("An older server missing the endpoint must leave the draft intact")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 404) }
  }

  func testMemberAndThreadDraftsUseTheirOwnRoutes() async throws {
    let threadID = UUID().uuidString
    let writes = Mutex<[String: ComposerDraft]>([:])
    let paths = Mutex<[String]>([])
    let draft = try JSONDecoder().decode(
      ComposerDraft.self,
      from: Data(
        #"{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Draft"},{"type":"chat_thread","threadId":"\#(threadID)","titleSnapshot":"Referenced"}]},"draftAttachments":null}"#
          .utf8))
    let fixture = ChatHTTPFixture.api(
      onHandledRequest: { request in
        paths.withLock { $0.append(request.httpMethod! + " " + request.url!.path) }
      },
      handler: { request in
        let path = request.url!.path
        guard
          ["/api/chat-drafts/composer", "/api/chat-threads/\(threadID)/composer-draft"].contains(
            path)
        else { throw URLError(.unsupportedURL) }
        if request.httpMethod == "PATCH" {
          let saved = try JSONDecoder().decode(ComposerDraft.self, from: chatRequestBody(request))
          writes.withLock { $0[path] = saved }
          return ChatHTTPResponse(status: 204, body: "")
        }
        guard request.httpMethod == "GET",
          request.value(forHTTPHeaderField: "X-Okou-Draft-Artifacts") == "1"
        else { throw URLError(.badServerResponse) }
        return try ChatHTTPResponse(json: draft)
      })
    let repository = ChatDraftRepository(client: fixture.client)
    for target in [ChatDraftTarget.workspace, .thread(threadID)] {
      let restored = try await repository.load(target)
      XCTAssertEqual(restored, draft)
      try await repository.save(restored, to: target)
      try await repository.save(ComposerDraft(), to: target)
    }
    XCTAssertEqual(
      paths.withLock { $0 },
      [
        "GET /api/chat-drafts/composer", "PATCH /api/chat-drafts/composer",
        "PATCH /api/chat-drafts/composer", "GET /api/chat-threads/\(threadID)/composer-draft",
        "PATCH /api/chat-threads/\(threadID)/composer-draft",
        "PATCH /api/chat-threads/\(threadID)/composer-draft"
      ])
    XCTAssertTrue(writes.withLock { $0.values.allSatisfy { $0 == ComposerDraft() } })
    let encoded =
      try JSONSerialization.jsonObject(with: JSONEncoder().encode(ComposerDraft()))
      as? [String: Any]
    XCTAssertTrue(encoded?["draftUserMessage"] is NSNull)
    XCTAssertTrue(encoded?["draftAttachments"] is NSNull)
  }
}

import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class MessageAttachmentTests: XCTestCase {
  func testHistoryAndSQLiteReopenKeepFileOnlyAndMixedAttachments() async throws {
    let fixture = ConversationHistoryFixture(rows: [
      try attachmentRow(1, text: ""), try attachmentRow(2, text: "Review these files")
    ])
    let cacheDirectory = CacheTestDirectory(owner: self)
    let scope = fixture.http.memberScope
    let conversation = fixture.conversation(cache: cacheDirectory.cache(scope: scope))
    await conversation.refresh()
    XCTAssertNil(conversation.error)
    XCTAssertEqual(conversation.messages.map(\.text), ["", "Review these files"])
    XCTAssertEqual(
      conversation.messages.first?.attachments.map(\.id), ["image", "movie", "pdf", "other"])
    let expected = conversation.messages
    conversation.close()
    let sync = ChatSync(
      client: fixture.http.client, cache: cacheDirectory.cache(scope: scope))
    let reopened = await sync.cachedHistory(threadID: ConversationHistoryFixture.threadID)
    XCTAssertEqual(reopened?.messages, expected)
    let foreign = ChatCacheScope(
      apiBaseURL: scope.apiBaseURL, userID: scope.userID, workspaceID: "foreign")
    let other = try await cacheDirectory.cache(scope: foreign).loadHistory(
      threadID: ConversationHistoryFixture.threadID)
    XCTAssertNil(other)
  }

  func testReplacingAndDismissingPreviewsCancelTheirOriginalReads() async throws {
    let oldStarted = expectation(description: "Old preview requested authorization")
    let nextStarted = expectation(description: "Replacement preview requested authorization")
    let oldGate = AsyncStream<Void>.makeStream()
    let nextGate = AsyncStream<Void>.makeStream()
    defer {
      oldGate.continuation.finish()
      nextGate.continuation.finish()
    }
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET", let url = request.url,
        url.path == "/api/web/file-url"
      else { throw URLError(.unsupportedURL) }
      let id = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
        .first(where: { $0.name == "file_id" })?.value
      switch id {
      case "old":
        oldStarted.fulfill()
        for await _ in oldGate.stream { break }
      case "next":
        nextStarted.fulfill()
        for await _ in nextGate.stream { break }
      default: throw URLError(.unsupportedURL)
      }
      return ChatHTTPResponse(status: 403, errorCode: "FORBIDDEN", message: "Retired")
    }
    let commands = ChatCommands(client: fixture.client, sync: ChatSync(client: fixture.client))
    defer { commands.closeFileCache() }
    let viewer = fixture.attachmentViewer(commands: commands)
    defer {
      viewer.close()
      viewer.artifacts.close()
    }
    viewer.open(.init(id: "old", filename: "old.txt", contentType: "text/plain"))
    let old = try XCTUnwrap(viewer.preview)
    let original = try own(old.store.get(old.file))
    await fulfillment(of: [oldStarted], timeout: 3)
    viewer.open(.init(id: "next", filename: "next.txt", contentType: "text/plain"))
    let next = try XCTUnwrap(viewer.preview)
    let replacement = try own(next.store.get(next.file))
    await fulfillment(of: [nextStarted], timeout: 3)
    viewer.dismiss()
    oldGate.continuation.finish()
    nextGate.continuation.finish()
    try await expectCancellation(original)
    try await expectCancellation(replacement)
    XCTAssertNil(viewer.preview)
  }

  private func own(_ task: Task<ChatAttachmentFile?, Error>) -> Task<ChatAttachmentFile?, Error> {
    addTeardownBlock {
      task.cancel()
      _ = await task.result
    }
    return task
  }

  private func expectCancellation(_ task: Task<ChatAttachmentFile?, Error>) async throws {
    do {
      _ = try await task.value
      XCTFail("A retired preview must cancel its original request")
    } catch {
      XCTAssertTrue(error is CancellationError || (error as? URLError)?.code == .cancelled)
    }
  }
}

extension ChatHTTPFixture {
  @MainActor func attachmentViewer(commands: ChatCommands) -> MessageAttachmentStore {
    let artifacts = MessageArtifactStore(
      service: commands.artifacts, webURL: baseURL,
      markdown: MessageMarkdownCache(baseURL: baseURL),
      graph: makeTestWorkspaceGraph(), didFail: { _ in })
    return MessageAttachmentStore(commands: commands, artifacts: artifacts, didFail: { _ in })
  }
}

private func attachmentRow(_ sequence: Int, text: String) throws -> String {
  let files: [[String: String]] = [
    [
      "type": "file", "fileId": "image", "filenameSnapshot": "Coast.png",
      "contentType": "image/png"
    ],
    [
      "type": "file", "fileId": "movie", "filenameSnapshot": "Walkthrough.mov",
      "contentType": "video/quicktime"
    ],
    [
      "type": "file", "fileId": "pdf", "filenameSnapshot": "Project brief.pdf",
      "contentType": "application/pdf"
    ],
    [
      "type": "file", "fileId": "other", "filenameSnapshot": "Archive.custom",
      "contentType": "application/octet-stream"
    ]
  ]
  let parts = text.isEmpty ? files : [["type": "text", "text": text]] + files
  let row: [String: Any] = [
    "id": ConversationHistoryFixture.id(sequence), "seqId": sequence,
    "chatThreadId": ConversationHistoryFixture.threadID,
    "createdAt": "2026-10-20T00:00:00Z", "eventType": "input.prompt", "runId": NSNull(),
    "revokesEventId": NSNull(), "payload": ["userMessage": ["version": 1, "parts": parts]]
  ]
  return try JSONSerialization.string(withJSONObject: row)
}

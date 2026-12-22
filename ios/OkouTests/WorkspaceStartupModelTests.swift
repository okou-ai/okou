import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceStartupModelTests: XCTestCase {
  func testQueuedListChangeReconcilesAModelConflictDiscoveredByTheNewRow() async throws {
    let id = ModelHTTPFixtures.threadID
    let changed = Mutex(false)
    let fixture = workspaceStoreFixture { request in
      let updated = changed.withLock { $0 }
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        let model = updated ? "claude-model" : "auto"
        return ChatHTTPResponse.threadSnapshot(
          archive: """
            {"chatThreads":[{"id":"\(id)","title":"Example","selectedModel":"\(model)","createdAt":"\(storeDate)","updatedAt":"\(storeDate)","sortAt":"\(storeDate)","pinnedAt":null,"renamedAt":null,"archived":false}]}
            """)
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      default:
        guard var response = ModelHTTPFixtures.authenticatedWorkspaceRead(request) else {
          throw URLError(.unsupportedURL)
        }
        if updated, request.url?.path == "/api/chat-threads/\(id)/metadata" {
          response.body = response.body.replacingOccurrences(
            of: #""selectedModel":"codex-model""#, with: #""selectedModel":"claude-model""#)
        }
        return response
      }
    }
    let workspace = fixture.workspace()
    defer { await workspace.close().value }
    await workspace.refresh([.threadList])
    workspace.selectChat(id)
    let selection = try XCTUnwrap(workspace.selectedConversation?.modelSelection)
    // The sheet has already confirmed a choice newer than the sidebar snapshot.
    await selection.open()
    XCTAssertEqual(selection.selection.model, "codex-model")
    changed.withLock { $0 = true }
    workspace.requestRefresh(.threadList)
    await workspace.resumePendingRefresh()?.value
    XCTAssertEqual(selection.selection.model, "claude-model")
    XCTAssertTrue(selection.canSend)
  }

  func testHistoryCoalescesWhileAnEarlierModelRefreshIsBlocked() async throws {
    let release = HTTPResponseGate()
    let began = expectation(description: "A model change is waiting for HTTP")
    let modelReads = Mutex(0)
    let historyReads = Mutex(0)
    let fixture = ConversationHistoryFixture(
      count: 2,
      beforeEventRows: { _ in historyReads.withLock { $0 += 1 } },
      additional: { request in
        guard request.httpMethod == "GET",
          let response = ModelHTTPFixtures.authenticatedWorkspaceRead(request)
        else { throw URLError(.unsupportedURL) }
        if request.url?.path == "/api/v2/models" {
          let shouldHold = modelReads.withLock { count in
            count += 1
            return count == 2
          }
          if shouldHold {
            began.fulfill()
            await release.wait()
          }
        }
        return response
      })
    // Persist the first snapshot so a subsequent notification uses one incremental tail.
    // Without storage the replacement stays uncommitted and every read confirms it again.
    let cache = CacheTestDirectory(owner: self).cache(scope: fixture.http.memberScope)
    let workspace = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL, cache: cache)
    defer {
      release.open()
      await workspace.close().value
    }
    await workspace.refresh([.threadList])
    await workspace.newModelSelection.open()
    workspace.selectChat(ConversationHistoryFixture.threadID)
    let chat = try XCTUnwrap(workspace.selectedConversation)
    await chat.refresh()
    XCTAssertEqual(chat.messages.count, 2)
    workspace.requestRefresh(.runModels)
    await fulfillment(of: [began], timeout: 3)
    let previous = historyReads.withLock { $0 }
    fixture.appendMessage()
    for _ in 0..<10 {
      workspace.requestRefresh(.history(threadID: ConversationHistoryFixture.threadID))
    }
    try await waitForBusinessResult(watching: chat) { chat.messages.count == 3 }
    release.open()
    await workspace.resumePendingRefresh()?.value
    XCTAssertEqual(historyReads.withLock { $0 }, previous + 1)
    XCTAssertEqual(workspace.newModelSelection.selection.model, "codex-model")
  }

  func testStartupPresentsMessagesWhileInitialModelReadIsPending() async throws {
    let release = HTTPResponseGate()
    defer { release.open() }
    let began = expectation(description: "The initial model read is pending")
    let modelReads = Mutex(0)
    let fixture = ConversationHistoryFixture(
      count: 2,
      additional: { request in
        guard request.httpMethod == "GET", let path = request.url?.path, request.url?.query == nil
        else { throw URLError(.unsupportedURL) }
        if let response = ModelHTTPFixtures.authenticatedWorkspaceRead(request) {
          if path == "/api/v2/models" {
            let first = modelReads.withLock { value in
              value += 1
              return value == 1
            }
            if first {
              began.fulfill()
              await release.wait()
            }
          }
          return response
        }
        switch path {
        case "/api/indicators": return ChatHTTPResponse(body: #"{"unreadAt":{},"threads":{}}"#)
        case "/api/chat-drafts/composer",
          "/api/chat-threads/\(ConversationHistoryFixture.threadID)/composer-draft":
          return ChatHTTPResponse(
            body: #"{"draftUserMessage":null,"draftAttachments":null}"#)
        case "/api/realtime/token":
          return ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Fixture offline"}}"#)
        default: throw URLError(.unsupportedURL)
        }
      })
    let workspace = WorkspaceStore(
      client: fixture.http.client, webURL: fixture.http.baseURL,
      modelBootstrap: WorkspaceReadBootstrap())
    workspace.selectedThreadID = ConversationHistoryFixture.threadID
    let models = Task.immediate { await workspace.newModelSelection.open() }
    let startup = Task {
      await workspace.start(userID: "startup-user", workspaceID: "startup-workspace")
    }
    addTeardownBlock { @MainActor in
      release.open()
      startup.cancel()
      let closing = workspace.close()
      models.cancel()
      await startup.value
      await models.value
      await closing.value
    }
    await fulfillment(of: [began], timeout: 3)
    try await waitForBusinessResult(
      watching: workspace.selectedConversationValue, in: workspace.graph
    ) { workspace.selectedConversation != nil }
    let selected = try XCTUnwrap(workspace.selectedConversation)
    try await waitForBusinessResult(watching: selected) { selected.messages.count == 2 }
    XCTAssertEqual(workspace.list.threads.map(\.id), [ConversationHistoryFixture.threadID])
    release.open()
    await startup.value
    await models.value
    XCTAssertEqual(workspace.newModelSelection.selection.model, "codex-model")
  }
}

import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceStartupModelTests: XCTestCase {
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
            body: #"{"revision":"0","document":null,"clientMutationId":null}"#)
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

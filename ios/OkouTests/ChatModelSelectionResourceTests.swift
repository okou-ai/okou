import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatModelSelectionResourceTests: XCTestCase {
  func testExplicitRefreshCancelsTheOriginalMetadataAndPublishesTheFreshRead() async throws {
    let gate = HTTPResponseGate()
    let began = expectation(description: "The old metadata response is held")
    let cancelled = expectation(description: "The original metadata HTTP request was cancelled")
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      let response = try ModelHTTPFixtures.response(request)
      if request.url?.path == metadataPath {
        let count = reads.withLock {
          $0 += 1
          return $0
        }
        if count == 1 {
          began.fulfill()
          await withTaskCancellationHandler {
            await gate.wait()
          } onCancel: {
            cancelled.fulfill()
          }
        }
        return ChatHTTPResponse(body: count == 1 ? ModelHTTPFixtures.metadata : changedMetadata)
      }
      return response
    }
    let models = modelStore(fixture)
    let selection = ChatModelSelectionStore(models: models, thread: thread())
    let initial = Task.immediate { await selection.open() }
    addTeardownBlock { @MainActor in
      selection.close()
      models.close()
      gate.open()
      initial.cancel()
      await initial.value
      withExtendedLifetime(fixture) {}
    }
    await fulfillment(of: [began], timeout: 3)
    await selection.refresh()
    await fulfillment(of: [cancelled], timeout: 3)
    await initial.value
    let value = try await models.stateStore.get(selection.metadataValue).value
    XCTAssertEqual(value?.model, "claude-model")
    XCTAssertEqual(selection.selection.model, "claude-model")
    XCTAssertTrue(selection.canSend)
    XCTAssertEqual(reads.withLock { $0 }, 2)
  }

  func testSavingAppliesConfirmedSelectionWithoutRedundantMetadataReadback() async throws {
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "POST",
        request.url?.path == "/api/chat-threads/\(ModelHTTPFixtures.threadID)/model-selection"
      {
        let body = try XCTUnwrap(
          JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
        XCTAssertEqual(body["model"] as? String, "claude-model")
        return ChatHTTPResponse(status: 204, body: "")
      }
      let response = try ModelHTTPFixtures.response(request)
      if request.url?.path == metadataPath {
        reads.withLock { $0 += 1 }
        return ChatHTTPResponse(body: ModelHTTPFixtures.metadata)
      }
      return response
    }
    let models = modelStore(fixture)
    let selection = ChatModelSelectionStore(models: models, thread: thread())
    addTeardownBlock { @MainActor in
      selection.close()
      models.close()
      withExtendedLifetime(fixture) {}
    }
    await selection.open()
    let previous = try await models.stateStore.get(selection.metadataValue).value
    XCTAssertEqual(previous?.model, "codex-model")
    let committed = await selection.apply(selection.selection.choosing(model: "claude-model"))
    XCTAssertTrue(committed)
    XCTAssertEqual(selection.selection.model, "claude-model")
    XCTAssertTrue(selection.canSend)
    XCTAssertEqual(reads.withLock { $0 }, 1)
  }

  private func modelStore(_ fixture: ChatHTTPFixture) -> ChatModelStore {
    ChatModelStore(client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
  }

  private func thread() -> ChatThread {
    ChatThread(
      id: ModelHTTPFixtures.threadID,
      title: "Example", selectedModel: "codex-model", createdAt: Date(), updatedAt: Date(),
      sortAt: Date())
  }
}

private let metadataPath = "/api/chat-threads/\(ModelHTTPFixtures.threadID)/metadata"

private let changedMetadata = ModelHTTPFixtures.metadata.replacingOccurrences(
  of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")

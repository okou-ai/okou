import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceNewChatTests: XCTestCase {
  func testStartingANewChatClearsTheSelectedThread() async {
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[{"id":"\(storeThreadID)","title":"Existing chat","createdAt":"\(storeDate)","updatedAt":"\(storeDate)","sortAt":"\(storeDate)"}],"latestEventId":null,"latestSeqId":null}
            """)
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
      case "/api/indicators":
        return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let store = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.refresh()

    store.startNewChat()
    XCTAssertNil(store.selectedThreadID)

    store.selectChat(storeThreadID)
    XCTAssertEqual(store.selectedThreadID, storeThreadID)
    store.startNewChat()
    XCTAssertNil(store.selectedThreadID)
  }

  func testNewChatDoesNotCreateUntilSendAndKeepsDraftIfCreationFails() async {
    let requests = Mutex<[String]>([])
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "GET", request.url?.path == "/api/v2/models" {
        return userModelsResponse()
      }
      guard request.httpMethod == "POST", request.url?.path == "/api/chat-threads" else {
        throw URLError(.unsupportedURL)
      }
      requests.withLock { $0.append("/api/chat-threads") }
      return ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Unavailable\"}}")
    }
    let store = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer { await store.close().value }
    store.selectedThreadID = storeThreadID
    store.newChatDraft = "Old draft"

    store.startNewChat()
    XCTAssertNil(store.selectedThreadID)
    XCTAssertEqual(store.newChatDraft, "Old draft")
    XCTAssertTrue(requests.withLock { $0.isEmpty })
    store.newComposer.clear()
    XCTAssertEqual(store.newChatDraft, "")

    store.newChatDraft = "First message"
    await store.sendNewChat()
    XCTAssertNil(store.selectedThreadID)
    XCTAssertEqual(store.newChatDraft, "First message")
    XCTAssertEqual(requests.withLock { $0 }, ["/api/chat-threads"])
    XCTAssertNotNil(store.error)
  }

  func testDelayedCreateResponsePreservesOneLatestThreadFromList() async throws {
    let createStarted = expectation(description: "Create has committed but its response is delayed")
    let releaseCreateResponse = HTTPResponseGate()
    let fixture = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/v2/models" where request.httpMethod == "GET": return userModelsResponse()
      case "/api/chat-threads":
        guard request.httpMethod == "POST" else { throw URLError(.unsupportedURL) }
        createStarted.fulfill()
        await releaseCreateResponse.wait()
        return ChatHTTPResponse(
          status: 201,
          body: """
            {"id":"\(storeThreadID)","title":null,"createdAt":"\(storeDate)","selectedModel":null,"serviceTier":null}
            """)
      case "/api/chat-threads/snapshot" where request.httpMethod == "GET":
        return threadSnapshot(title: "Latest title")
      case "/api/chat-threads/events" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
      case "/api/indicators" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let store = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL)
    defer {
      let closing = store.close()
      releaseCreateResponse.open()
      await closing.value
    }
    let creation = Task { await store.createChat() }
    await fulfillment(of: [createStarted], timeout: 2)

    await store.refresh()
    XCTAssertEqual(store.list.threads.map(\.title), ["Latest title"])
    releaseCreateResponse.open()
    _ = await creation.value

    XCTAssertEqual(store.list.threads.map(\.id), [storeThreadID])
    XCTAssertEqual(store.list.threads.map(\.title), ["Latest title"])
    XCTAssertEqual(store.selectedThreadID, storeThreadID)
    XCTAssertNil(store.error)
  }
}

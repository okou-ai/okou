import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceNewChatTests: XCTestCase {
  func testNewChatDoesNotCreateUntilSendAndKeepsDraftIfCreationFails() async {
    let requests = Mutex<[String]>([])
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "GET", request.url?.path == "/api/v2/models" {
        return userModelsResponse()
      }
      guard request.httpMethod == "POST", request.url?.path == "/api/chat/events" else {
        throw URLError(.unsupportedURL)
      }
      requests.withLock { $0.append("/api/chat/events") }
      return ChatHTTPResponse(
        status: 503, errorCode: "EVENT_DELIVERY_UNAVAILABLE", message: "Unavailable")
    }
    let store = fixture.workspace()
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
    XCTAssertEqual(requests.withLock { $0 }, ["/api/chat/events"])
    XCTAssertNotNil(store.error)
  }

  func testLostFirstReceiptRestoresAndOnlyReplaysAfterAnExplicitMiss() async throws {
    for committed in [true, false] {
      let directory = CacheTestDirectory(owner: self)
      let fixture = AttachmentFlowFixture(failSend: true, acceptBeforeFailure: committed)
      let attempt: WorkspaceStore.FirstInputAttempt
      do {
        let store = fixture.http.workspace(draftsIn: directory)
        defer { await store.close().value }
        await store.prepareWorkspaceComposer()
        store.newChatDraft = "One first input"
        await store.sendNewChat()
        attempt = try XCTUnwrap(store.shell.firstInput)
        XCTAssertNil(store.selectedThreadID)
        XCTAssertEqual(store.newChatDraft, "One first input")
        await store.sendNewChat()
      }

      let restored = fixture.http.workspace(draftsIn: directory)
      defer { await restored.close().value }
      await restored.prepareWorkspaceComposer()
      try await waitForBusinessResult(watching: restored) {
        !restored.isCreating && (restored.selectedThreadID != nil || restored.error != nil)
      }
      XCTAssertEqual(fixture.state.value.withLock { $0.messages.count }, 1)
      XCTAssertEqual(fixture.state.value.withLock { $0.statusReads }, 1)
      if !committed {
        XCTAssertEqual(restored.shell.firstInput, attempt)
        XCTAssertEqual(restored.newChatDraft, "One first input")
        restored.newChatDraft = "A newer draft"
        await restored.checkFirstInput(retry: true)
        XCTAssertEqual(restored.newChatDraft, "A newer draft")
      } else {
        XCTAssertEqual(restored.newChatDraft, "")
      }
      let sent = fixture.state.value.withLock { $0.messages }
      XCTAssertEqual(sent.count, committed ? 1 : 2)
      XCTAssertEqual(sent.first, sent.last)
      XCTAssertEqual(fixture.state.value.withLock { $0.creations }, 0)
      XCTAssertNil(restored.shell.firstInput)
      XCTAssertEqual(restored.selectedThreadID, attempt.request.threadID)
      XCTAssertEqual(restored.selectedConversation?.messages.map(\.id), [attempt.request.eventID])
    }
  }

  func testRefusedIdentityCannotReplayEvenWhenTheInputIsMissing() async throws {
    let posts = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/v2/models" { return userModelsResponse() }
      if matchesChatRequest(request, method: "POST", path: "/api/chat/events") {
        posts.withLock { $0 += 1 }
        return ChatHTTPResponse(status: 409, errorCode: "CONFLICT", message: "Conflict")
      }
      guard request.httpMethod == "GET", request.url?.path.hasSuffix("/status") == true
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(status: 404, errorCode: "NOT_FOUND", message: "Not found")
    }
    let store = fixture.workspace()
    defer { await store.close().value }
    store.newChatDraft = "Do not duplicate me"
    await store.sendNewChat()
    XCTAssertFalse(try XCTUnwrap(store.shell.firstInput).canRetry)
    await store.checkFirstInput(retry: true)
    XCTAssertEqual(posts.withLock { $0 }, 1)
    XCTAssertNil(store.selectedThreadID)
    store.keepFirstInputDraft()
    XCTAssertNil(store.shell.firstInput)
    XCTAssertEqual(store.newChatDraft, "Do not duplicate me")
  }

  func testFailedStatusReadNeverRepostsAndDefiniteRejectionAllowsEditing() async throws {
    for rejected in [true, false] {
      let posts = Mutex(0)
      let fixture = ChatHTTPFixture.api { request in
        if request.url?.path == "/api/v2/models" { return userModelsResponse() }
        if matchesChatRequest(request, method: "POST", path: "/api/chat/events") {
          posts.withLock { $0 += 1 }
          return ChatHTTPResponse(
            status: rejected ? 400 : 503,
            errorCode: rejected ? "BAD_REQUEST" : "EVENT_DELIVERY_UNAVAILABLE",
            message: "Unavailable")
        }
        guard request.httpMethod == "GET", request.url?.path.hasSuffix("/status") == true
        else { throw URLError(.unsupportedURL) }
        throw URLError(.cannotConnectToHost)
      }
      let store = fixture.workspace()
      defer { await store.close().value }
      store.newChatDraft = "Recoverable"
      await store.sendNewChat()
      let original = store.shell.firstInput
      XCTAssertEqual(original == nil, rejected)
      await store.checkFirstInput(retry: true)
      XCTAssertEqual(store.shell.firstInput, original)
      XCTAssertEqual(store.newChatDraft, "Recoverable")
      XCTAssertEqual(posts.withLock { $0 }, 1)
      XCTAssertNil(store.selectedThreadID)
    }
  }

  func testProjectFirstInputKeepsSeparateCreationAndTargetsItsCreatedThread() async throws {
    let fixture = AttachmentFlowFixture()
    let store = fixture.http.workspace()
    defer { await store.close().value }
    let project = UUID().uuidString.lowercased()
    store.startNewChat(projectID: project)
    store.newChatDraft = "In this project"
    await store.sendNewChat()
    XCTAssertEqual(fixture.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(store.selectedThreadID, AttachmentFlowFixture.threadID)
    XCTAssertEqual(store.selectedConversation?.thread.projectId, project)
    XCTAssertEqual(try fixture.sentMessages().count, 1)
    XCTAssertNil(fixture.state.value.withLock { $0.firstThreadID })
  }

  func testDelayedCreateResponsePreservesOneLatestThreadFromList() async throws {
    let createStarted = expectation(description: "Create has committed but its response is delayed")
    let releaseCreateResponse = HTTPResponseGate()
    let fixture = ChatHTTPFixture.api { request in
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
    let store = fixture.workspace()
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

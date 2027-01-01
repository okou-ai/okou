import ChatData
import ChatDataTestSupport
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceSyncFeedbackTests: XCTestCase {
  func testRetryProjectsOnlyUntilTheFirstSnapshotEvenWhenThatSnapshotIsEmpty() async throws {
    let offline = Mutex(true)
    let http = ChatHTTPFixture.api { request in
      let response: ChatHTTPResponse
      if matchesChatRequest(request, method: "GET", path: "/api/projects/snapshot") {
        response = ChatHTTPResponse(body: #"{"projects":[],"latestEventId":null,"latestSeqId":0}"#)
      } else {
        response = try .emptyProjectChanges(request)
      }
      if offline.withLock({ $0 }) { throw URLError(.secureConnectionFailed) }
      return response
    }
    let app = http.workspace()
    defer { app.close() }
    func needsRetry() async throws -> Bool {
      await app.projects.refresh()
      let read = try app.projects.stateStore.get(app.projects.listValue)
      if case .failure = await read.result {
        return app.projects.currentPresentation.needsRetry(afterFailure: true)
      }
      XCTFail("The offline project refresh should fail")
      return false
    }
    let first = try await needsRetry()
    XCTAssertTrue(first)
    offline.withLock { $0 = false }
    await app.projects.refresh()
    offline.withLock { $0 = true }
    let cached = try await needsRetry()
    XCTAssertEqual(app.projects.projects, [])
    XCTAssertFalse(cached)
  }

  func testOneReadPerResourceAfterReconnectAndNoTimerRetryAfter503() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    await app.projects.activate()
    app.setPhase(.active)
    service.state.value.withLock { $0.reads.removeAll() }
    service.reject("events", status: 503)
    let success = await app.list.refresh(includingIndicators: false)
    XCTAssertFalse(success)
    XCTAssertEqual(service.state.value.withLock { $0.reads["/api/chat-threads/events"] }, 1)
    XCTAssertEqual(app.list.threads.first?.title, "Planning a useful week")
    app.setPhase(.background)
    app.setPhase(.active)
    XCTAssertNil(app.resumePendingRefresh())

    service.state.value.withLock { $0.reads.removeAll() }
    app.requestRefresh(.reconnected)
    await app.resumePendingRefresh()?.value
    let reads = service.state.value.withLock { $0.reads }
    for path in ["/api/chat-threads/events", "/api/projects/events", "/api/indicators"] {
      XCTAssertEqual(reads[path], 1, path)
    }
    XCTAssertEqual(app.projects.projects.first?.name, "Research")
    XCTAssertNil(app.threadFeedback)
  }

  func testRepeatedListFailuresKeepCachedRowsWithoutAnActionNotice() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    for shouldFail in [true, true, false, true] {
      if shouldFail { service.reject("events", status: 403) }
      let success = await app.list.refresh(includingIndicators: false)
      XCTAssertEqual(success, !shouldFail)
      XCTAssertNil(app.threadFeedback)
      await app.list.refreshIndicators()
      XCTAssertNil(app.threadFeedback)
    }
    XCTAssertEqual(app.list.threads.first?.title, "Planning a useful week")
  }

  func testHistoryFailuresStayQuietAcrossReselectionAndRecovery() async throws {
    let status = Mutex(200)
    let service = ConversationHistoryFixture(count: 4, eventRowsStatus: { status.withLock { $0 } })
    let app = service.http.workspace()
    defer { app.close() }
    await app.list.refresh()
    app.selectedThreadID = ConversationHistoryFixture.threadID
    let chat = try XCTUnwrap(app.selectedConversation)
    await chat.refresh()
    status.withLock { $0 = 403 }
    await chat.refresh()
    XCTAssertNotNil(chat.historySyncError)
    XCTAssertNil(app.threadFeedback)
    app.selectedThreadID = nil
    await app.list.refresh()
    app.selectedThreadID = ConversationHistoryFixture.threadID
    await chat.refresh()
    XCTAssertNil(app.threadFeedback)
    XCTAssertEqual(chat.messages.count, 4)
    status.withLock { $0 = 200 }
    await chat.refresh()
    status.withLock { $0 = 403 }
    await chat.refresh()
    XCTAssertNotNil(chat.historySyncError)
    XCTAssertNil(app.threadFeedback)
  }

  func testEachCachedChatRetainsItsOwnHistoryAcrossFailures() async throws {
    let fixture = SearchUnreadFixture()
    let app = fixture.workspace()
    defer { app.close() }
    await app.list.refresh()
    app.selectedThreadID = SearchUnreadFixture.id(1)
    let first = try XCTUnwrap(app.selectedConversation)
    await first.refresh()
    app.selectedThreadID = SearchUnreadFixture.id(2)
    let second = try XCTUnwrap(app.selectedConversation)
    await second.refresh()
    fixture.state.value.withLock { $0.historyOffline = true }
    await second.refresh()
    XCTAssertNotNil(second.historySyncError)
    XCTAssertNil(app.threadFeedback)
    app.selectedThreadID = first.thread.id
    await first.refresh()
    XCTAssertNotNil(first.historySyncError)
    XCTAssertFalse(first.messages.isEmpty)
    XCTAssertNil(app.threadFeedback)
    fixture.state.value.withLock { $0.historyOffline = false }
    await second.refresh()
    XCTAssertNil(second.historySyncError)
    XCTAssertNotNil(first.historySyncError)
    XCTAssertNil(app.threadFeedback)
    await first.refresh()
    fixture.state.value.withLock { $0.historyOffline = true }
    await first.refresh()
    XCTAssertNotNil(first.historySyncError)
    XCTAssertNil(app.threadFeedback)
  }
}

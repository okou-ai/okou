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

  func testListDismissalSurvivesAnotherFailureUntilTheListRecovers() async throws {
    let service = ThreadActionsFixture()
    let app = await service.open()
    defer { app.close() }
    func refresh() async -> Set<WorkspaceSyncFeedback.Source>? {
      let success = await app.list.refresh(includingIndicators: false)
      return app.syncFeedback.current.notice(
        listFailed: !success, indicatorsFailed: false, history: nil, hasInlineRecovery: false)
    }
    service.reject("events", status: 403)
    let first = await refresh()
    app.syncFeedback.dismiss(try XCTUnwrap(first))
    await app.list.refreshIndicators()
    service.reject("events", status: 403)
    let repeated = await refresh()
    XCTAssertNil(repeated)
    let recovered = await refresh()
    XCTAssertNil(recovered)
    service.reject("events", status: 403)
    let next = await refresh()
    XCTAssertNotNil(next)
    XCTAssertEqual(app.list.threads.first?.title, "Planning a useful week")
  }

  func testChatDismissalSurvivesReselectionAndAnUnrelatedListSuccess() async throws {
    let status = Mutex(200)
    let service = ConversationHistoryFixture(count: 4, eventRowsStatus: { status.withLock { $0 } })
    let app = service.http.workspace()
    defer { app.close() }
    await app.list.refresh()
    app.selectedThreadID = ConversationHistoryFixture.threadID
    let chat = try XCTUnwrap(app.selectedConversation)
    func notice(inline: Bool = false) -> Set<WorkspaceSyncFeedback.Source>? {
      app.syncFeedback.current.notice(
        listFailed: false, indicatorsFailed: false,
        history: (chat.thread.id, chat.currentSyncStatus), hasInlineRecovery: inline)
    }
    await chat.refresh()
    status.withLock { $0 = 403 }
    await chat.refresh()
    XCTAssertNil(notice(inline: true))
    app.syncFeedback.dismiss(try XCTUnwrap(notice()))
    app.selectedThreadID = nil
    await app.list.refresh()
    app.selectedThreadID = ConversationHistoryFixture.threadID
    await chat.refresh()
    XCTAssertNil(notice())
    XCTAssertEqual(chat.messages.count, 4)
    status.withLock { $0 = 200 }
    await chat.refresh()
    status.withLock { $0 = 403 }
    await chat.refresh()
    XCTAssertNotNil(notice())
  }
}

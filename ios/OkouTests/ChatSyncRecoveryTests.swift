import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatSyncRecoveryTests: XCTestCase {
  func testHistoryBatchRunsOncePerForegroundVisitAfterTheListIsReady() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace(cacheDirectory: CacheTestDirectory(owner: self))
    defer { await store.close().value }
    let first = expectation(description: "First foreground history batch")
    let second = expectation(description: "History batch after backgrounding")
    fixture.state.value.withLock {
      $0.onHistoryBatch = { count in
        if count == 1 { first.fulfill() } else { second.fulfill() }
      }
    }

    await store.refresh([.startup])
    store.setPhase(.active)
    await fulfillment(of: [first], timeout: 3)
    store.setPhase(.inactive)
    store.setPhase(.active)
    await store.refresh([.realtimeGap])
    XCTAssertEqual(fixture.state.value.withLock { $0.historyBatches }, 1)

    store.setPhase(.background)
    store.setPhase(.inactive)
    store.setPhase(.active)
    await store.resumePendingRefresh()?.value
    await fulfillment(of: [second], timeout: 3)
    XCTAssertEqual(fixture.state.value.withLock { $0.historyBatches }, 2)
  }

  func testContinuityGapAndManualRefreshReadChangesAfterAPreservedResume() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    store.setPhase(.active)
    await store.refresh([.startup])
    fixture.state.value.withLock { $0.title = "Recovered after a continuity gap" }
    await store.refresh([.realtimeResume])
    XCTAssertEqual(fixture.state.value.withLock { $0.listReads }, 1)

    store.requestRefresh(.realtimeGap)
    await store.resumePendingRefresh()?.value
    XCTAssertEqual(store.list.threads.first?.title, "Recovered after a continuity gap")
    fixture.state.value.withLock { $0.title = "Manually refreshed" }
    await store.refresh()
    XCTAssertEqual(store.list.threads.first?.title, "Manually refreshed")
    XCTAssertEqual(fixture.state.value.withLock { $0.listReads }, 3)
  }

  func testExhaustedReadRetriesKeepChatsAvailableAndManualRetryClearsTheSyncError() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.refresh([.threadList])
    store.selectChat(SyncRecoveryFixture.threadID)
    let before = fixture.state.value.withLock { state in
      state.listOffline = true
      return state.listReads
    }
    await store.refresh([.threadList])

    XCTAssertEqual(fixture.state.value.withLock { $0.listReads } - before, 3)
    XCTAssertEqual(store.list.threads.first?.title, "Saved chat")
    XCTAssertNotNil(store.selectedConversation)
    XCTAssertNil(store.list.actionError)
    // The sidebar, search, and sync banner now observe this original failed Task.
    do {
      try await store.list.stateStore.get(store.list.listValue).value
      XCTFail("The shared chat-list read must retain the exhausted HTTP failure")
    } catch {
      XCTAssertEqual((error as? URLError)?.code, .networkConnectionLost)
    }

    fixture.state.value.withLock {
      $0.listOffline = false
      $0.title = "Recovered chat"
    }
    await store.refresh([.threadList])
    XCTAssertEqual(store.list.threads.first?.title, "Recovered chat")
    do {
      try await store.list.stateStore.get(store.list.listValue).value
    } catch {
      XCTFail("Explicit retry must replace the failed chat-list Task: \(error)")
    }
    XCTAssertNil(store.list.syncError)
    XCTAssertNil(store.synchronizationState)
  }

  func testBackgroundCancelsListIndicatorAndHistoryReadsAndForegroundCatchesUp() async throws {
    let paths: [(String, ChatInvalidation)] = [
      ("/api/chat-threads/snapshot", .threadList),
      ("/api/indicators", .readCursor),
      (
        "/api/chat-threads/\(SyncRecoveryFixture.threadID)/event-rows",
        .history(threadID: SyncRecoveryFixture.threadID)
      )
    ]
    for (path, invalidation) in paths {
      let fixture = SyncRecoveryFixture()
      let store = fixture.workspace()
      let response = SyncRecoveryGate()
      defer {
        let closing = store.close()
        response.open()
        await closing.value
      }
      store.setPhase(.active)
      await store.refresh([.threadList])
      store.selectChat(SyncRecoveryFixture.threadID)
      let conversation = try XCTUnwrap(store.selectedConversation)
      await conversation.refresh()
      XCTAssertEqual(conversation.messages.map(\.text), ["Saved answer"])

      let started = expectation(description: "HTTP read started: " + path)
      let cancelled = expectation(description: "HTTP read cancelled: " + path)
      fixture.state.value.withLock {
        $0.blockedPath = path
        $0.beforeResponse = {
          started.fulfill()
          await withTaskCancellationHandler {
            await response.wait()
          } onCancel: {
            cancelled.fulfill()
          }
          throw URLError(.networkConnectionLost)
        }
      }
      let reading = Task { await store.refresh([invalidation]) }
      defer { reading.cancel() }
      await fulfillment(of: [started], timeout: 3)
      store.setPhase(.background)
      await fulfillment(of: [cancelled], timeout: 3)
      await reading.value
      store.requestRefresh(.threadList)
      await store.refresh()
      XCTAssertEqual(conversation.messages.map(\.text), ["Saved answer"])
      XCTAssertNil(store.list.error)
      XCTAssertNil(conversation.error)

      fixture.state.value.withLock {
        $0.blockedPath = nil
        $0.beforeResponse = nil
        $0.title = "After foreground"
        $0.messages.append("New answer")
      }
      response.open()
      store.setPhase(.active)
      store.requestRefresh()
      try await waitForBusinessResult(watching: store.list.threadsValue, in: store.graph) {
        store.list.threads.first?.title == "After foreground"
      }
      try await waitForBusinessResult(watching: conversation) {
        conversation.messages.last?.text == "New answer"
      }
      XCTAssertNil(store.list.error)
      XCTAssertNil(conversation.error)
    }
  }

  func testActionFailureIsNotResubmittedOrErasedBySuccessfulAutomaticReads() async throws {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.refresh([.threadList])
    let thread = try XCTUnwrap(store.list.threads.first)
    fixture.state.value.withLock { $0.renameOffline = true }
    let renamed = await store.list.rename(thread, title: "New title")
    XCTAssertFalse(renamed)
    XCTAssertEqual(fixture.state.value.withLock { $0.renameRequests }, 1)
    XCTAssertNotNil(store.list.actionError)
    XCTAssertNil(store.list.syncError)

    await store.refresh([.threadList])
    XCTAssertEqual(fixture.state.value.withLock { $0.renameRequests }, 1)
    XCTAssertNotNil(store.list.actionError)
    XCTAssertNil(store.list.syncError)
    store.list.dismissError()
    XCTAssertNil(store.list.error)
  }
}

private final class SyncRecoveryFixture: Sendable {
  static let threadID = "61000000-0000-4000-8000-000000000001"
  private static let date = "2026-10-24T00:00:00Z"

  struct Values: Sendable {
    var title = "Saved chat"
    var messages = ["Saved answer"]
    var historyBatches = 0
    var onHistoryBatch: (@Sendable (Int) -> Void)?
    var listReads = 0
    var listFailures = 0
    var listOffline = false
    var renameOffline = false
    var renameRequests = 0
    var blockedPath: String?
    var beforeResponse: (@Sendable () async throws -> Void)?
  }
  final class State: Sendable {
    let value = Mutex(Values())
  }
  let state = State()
  private let fixture: ChatHTTPFixture

  init() {
    let state = state
    fixture = ChatHTTPFixture.api { request in
      let path = request.url?.path ?? ""
      let writing =
        path == "/api/chat/events/catch-up"
        || path == "/api/chat-threads/\(Self.threadID)/rename"
      guard request.httpMethod == (writing ? "POST" : "GET") else {
        throw URLError(.unsupportedURL)
      }
      if path == "/api/chat-threads/\(Self.threadID)/event-rows" {
        _ = try requireChatEventRowsRequest(request, threadID: Self.threadID) { seq in
          guard seq <= state.value.withLock({ $0.messages.count }) else { return nil }
          return String(format: "61000000-0000-4000-8000-%012d", seq)
        }
      }
      if let wait = state.value.withLock({ $0.blockedPath == path ? $0.beforeResponse : nil }) {
        try await wait()
      }
      switch path {
      case "/api/chat-threads/snapshot":
        let result = state.value.withLock { value in
          value.listReads += 1
          let failing = value.listOffline || value.listFailures > 0
          value.listFailures = max(0, value.listFailures - 1)
          return (value.title, failing)
        }
        if result.1 {
          throw URLError(.networkConnectionLost)
        }
        return ChatHTTPResponse.threadSnapshot(
          archive: """
            {"chatThreads":[{"id":"\(Self.threadID)",\
            "title":"\(result.0)","sortAt":"\(Self.date)","createdAt":"\(Self.date)",\
            "updatedAt":"\(Self.date)","pinnedAt":null,"renamedAt":null,"archived":false}]}
            """)
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/chat/events/catch-up":
        state.value.withLock {
          $0.historyBatches += 1
          $0.onHistoryBatch?($0.historyBatches)
        }
        return ChatHTTPResponse(
          body: #"{"events":{"\#(Self.threadID)":[]},"notFoundThreads":[]}"#)
      case "/api/indicators":
        return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
      case "/api/chat-threads/\(Self.threadID)/event-snapshot":
        return missingHistorySnapshot()
      case "/api/chat-threads/\(Self.threadID)/event-rows":
        let messages = state.value.withLock { $0.messages }
        let rows = messages.enumerated().map { index, text in
          """
          {"id":"61000000-0000-4000-8000-\(String(format: "%012d", index + 1))",\
          "chatThreadId":"\(Self.threadID)","runId":null,"revokesEventId":null,\
          "contextType":null,"contextId":null,"runEventSequenceNumber":null,"runEventId":null,\
          "seqId":\(index + 1),"createdAt":"\(Self.date)","eventType":"output.message",\
          "payload":{"content":"\(text)"}}
          """
        }
        return try chatEventRowsResponse(request, threadID: Self.threadID, rows: rows)
      case "/api/chat-threads/\(Self.threadID)" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
      case "/api/chat-threads/\(Self.threadID)/rename":
        let offline = state.value.withLock {
          $0.renameRequests += 1
          return $0.renameOffline
        }
        if offline { throw URLError(.networkConnectionLost) }
        return ChatHTTPResponse(status: 204, body: "")
      default:
        throw URLError(.unsupportedURL)
      }
    }
  }

  @MainActor
  func workspace(cacheDirectory: CacheTestDirectory? = nil) -> WorkspaceStore {
    let cache = cacheDirectory?.cache(
      scope: ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace"))
    return WorkspaceStore(
      client: fixture.client, webURL: fixture.baseURL, cache: cache, readRetrySleep: { _ in })
  }
}

private final class SyncRecoveryGate: Sendable {
  private struct State {
    var open = false
    var waiters: [CheckedContinuation<Void, Never>] = []
  }
  private let state = Mutex(State())

  func open() {
    let waiters = state.withLock { value in
      value.open = true
      let waiters = value.waiters
      value.waiters.removeAll()
      return waiters
    }
    for waiter in waiters { waiter.resume() }
  }

  func wait() async {
    await withCheckedContinuation { continuation in
      state.withLock { value in
        if value.open {
          continuation.resume()
        } else {
          value.waiters.append(continuation)
        }
      }
    }
  }
}

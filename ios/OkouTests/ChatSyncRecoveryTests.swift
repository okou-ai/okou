import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatSyncRecoveryTests: XCTestCase {
  func testStartupAndHealthyForegroundKeepTheListUntilAnActualChange() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
    defer { await store.close().value }
    store.setPhase(.active)
    await store.refresh([.startup])
    XCTAssertEqual(store.list.threads.first?.title, "Saved chat")

    fixture.state.value.withLock { $0.title = "Changed after startup" }
    await store.refresh([.initialSubscriptions])
    store.setPhase(.background)
    store.setPhase(.active)
    await store.resumePendingRefresh()?.value
    XCTAssertEqual(fixture.state.value.withLock { $0.listReads }, 1)
    XCTAssertEqual(store.list.threads.first?.title, "Saved chat")

    store.requestRefresh(.threadList)
    await store.resumePendingRefresh()?.value
    XCTAssertEqual(store.list.threads.first?.title, "Changed after startup")
    XCTAssertEqual(fixture.state.value.withLock { $0.listReads }, 2)
  }

  func testListChangeReceivedInBackgroundIsReadOnReturn() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
    defer { await store.close().value }
    store.setPhase(.active)
    await store.refresh([.threadList])
    store.setPhase(.background)
    fixture.state.value.withLock { $0.title = "Changed on another device" }
    store.requestRefresh(.threadList)

    store.setPhase(.active)
    await store.resumePendingRefresh()?.value

    XCTAssertEqual(store.list.threads.first?.title, "Changed on another device")
    XCTAssertEqual(fixture.state.value.withLock { $0.listReads }, 2)
  }

  func testStartupDeferredByBackgroundStillReadsTheListOnReturn() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
    defer { await store.close().value }
    store.setPhase(.background)
    await store.refresh([.startup])
    fixture.state.value.withLock { $0.title = "Startup completed on return" }

    store.setPhase(.active)
    await store.resumePendingRefresh()?.value

    XCTAssertEqual(store.list.threads.first?.title, "Startup completed on return")
    XCTAssertEqual(fixture.state.value.withLock { $0.listReads }, 1)
  }

  func testAnInterruptedListReadResumesWithoutAnotherNotification() async throws {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
    let response = SyncRecoveryGate()
    let started = expectation(description: "The list HTTP read started")
    let cancelled = expectation(description: "Background cancelled the list HTTP read")
    store.setPhase(.active)
    await store.refresh([.threadList])
    fixture.state.value.withLock {
      $0.blockedPath = "/api/chat-threads/snapshot"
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
    let reading = Task { await store.refresh([.threadList]) }
    addTeardownBlock {
      reading.cancel()
      let closing = await store.close()
      response.open()
      await reading.value
      await closing.value
    }
    await fulfillment(of: [started], timeout: 3)
    store.setPhase(.background)
    await fulfillment(of: [cancelled], timeout: 3)
    await reading.value
    fixture.state.value.withLock {
      $0.blockedPath = nil
      $0.beforeResponse = nil
      $0.title = "Interrupted read recovered"
    }

    store.setPhase(.active)
    await store.resumePendingRefresh()?.value

    XCTAssertEqual(store.list.threads.first?.title, "Interrupted read recovered")
    XCTAssertNil(store.list.error)
    response.open()
  }

  func testContinuityGapAndManualRefreshReadChangesAfterAPreservedResume() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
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

  func testTransientListFailureKeepsSavedChatsAndRecoversWithoutAnActionError() async {
    let fixture = SyncRecoveryFixture()
    let retryStarted = expectation(description: "Read is waiting to retry")
    let retry = SyncRecoveryGate()
    let store = fixture.workspace { _ in
      retryStarted.fulfill()
      await retry.wait()
      try Task.checkCancellation()
    }
    defer {
      let closing = store.close()
      retry.open()
      await closing.value
    }
    await store.refresh([.threadList])
    store.selectChat(SyncRecoveryFixture.threadID)
    fixture.state.value.withLock {
      $0.listFailures = 1
      $0.title = "Updated chat"
    }
    let refreshing = Task { await store.refresh([.threadList]) }
    defer { refreshing.cancel() }
    await fulfillment(of: [retryStarted], timeout: 3)
    XCTAssertEqual(store.list.threads.first?.title, "Saved chat")
    XCTAssertNotNil(store.selectedConversation)
    XCTAssertNil(store.list.syncError)
    XCTAssertNil(store.list.actionError)

    retry.open()
    await refreshing.value
    XCTAssertEqual(store.list.threads.first?.title, "Updated chat")
    XCTAssertNil(store.list.error)
  }

  func testServerAndRateLimitRecoveryKeepsChatsAndHonorsTheServerDeadline() async {
    for (status, retryAfter) in [(503, nil), (429, "17")] {
      let fixture = SyncRecoveryFixture()
      let delays = Mutex<[Duration]>([])
      let store = fixture.workspace { delay in delays.withLock { $0.append(delay) } }
      defer { await store.close().value }
      await store.refresh([.threadList])
      fixture.state.value.withLock {
        $0.listFailures = 1
        $0.listHTTPStatus = status
        $0.retryAfter = retryAfter
        $0.title = "Recovered after server failure"
      }

      await store.refresh([.threadList])

      XCTAssertEqual(store.list.threads.first?.title, "Recovered after server failure")
      XCTAssertEqual(delays.withLock { $0 }, [Duration.seconds(status == 429 ? 17 : 1)])
      XCTAssertNil(store.synchronizationState)
    }
  }

  func testExhaustedReadRetriesKeepChatsAvailableAndManualRetryClearsTheSyncError() async {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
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
      let store = fixture.workspace { _ in }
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

  func testForegroundReadOutlivesDelayedCancellationOfThePreviousRetry() async {
    let fixture = SyncRecoveryFixture()
    let retry = SyncRecoveryGate()
    let waiting = expectation(description: "Retry delay started")
    let cancelled = expectation(description: "Retry delay cancelled")
    let store = fixture.workspace { _ in
      waiting.fulfill()
      await withTaskCancellationHandler {
        await retry.wait()
      } onCancel: {
        cancelled.fulfill()
      }
      try Task.checkCancellation()
    }
    defer {
      let closing = store.close()
      retry.open()
      await closing.value
    }
    store.setPhase(.active)
    await store.refresh([.threadList])
    fixture.state.value.withLock { $0.listFailures = 1 }
    let reading = Task { await store.refresh([.threadList]) }
    defer { reading.cancel() }
    await fulfillment(of: [waiting], timeout: 3)
    store.setPhase(.background)
    await fulfillment(of: [cancelled], timeout: 3)
    fixture.state.value.withLock { $0.title = "Fresh foreground read" }
    store.setPhase(.active)
    await store.refresh([.threadList])
    retry.open()
    await reading.value
    XCTAssertEqual(store.list.threads.first?.title, "Fresh foreground read")
    XCTAssertNil(store.list.error)
  }

  func testLeavingOneCallerKeepsTheCoalescedHistoryRefreshAlive() async throws {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
    let response = SyncRecoveryGate()
    defer {
      let closing = store.close()
      response.open()
      await closing.value
    }
    await store.refresh([.threadList])
    store.selectChat(SyncRecoveryFixture.threadID)
    let conversation = try XCTUnwrap(store.selectedConversation)
    await conversation.refresh()
    let started = expectation(description: "View-owned history read started")
    fixture.state.value.withLock {
      $0.blockedPath = "/api/chat-threads/\(SyncRecoveryFixture.threadID)/event-rows"
      $0.beforeResponse = {
        started.fulfill()
        await response.wait()
      }
    }
    let viewRead = Task { await conversation.refresh() }
    addTeardownBlock {
      viewRead.cancel()
      response.open()
      await viewRead.value
    }
    await fulfillment(of: [started], timeout: 3)
    let workspaceRead = Task.immediate {
      await store.refresh([.history(threadID: SyncRecoveryFixture.threadID)])
    }
    addTeardownBlock {
      workspaceRead.cancel()
      response.open()
      await workspaceRead.value
    }
    viewRead.cancel()
    fixture.state.value.withLock {
      $0.blockedPath = nil
      $0.beforeResponse = nil
      $0.messages.append("Answer received while leaving the view")
    }
    response.open()
    await workspaceRead.value
    await viewRead.value
    XCTAssertEqual(conversation.messages.last?.text, "Answer received while leaving the view")
    XCTAssertNil(conversation.error)
  }

  func testActionFailureIsNotResubmittedOrErasedBySuccessfulAutomaticReads() async throws {
    let fixture = SyncRecoveryFixture()
    let store = fixture.workspace { _ in }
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
    var listReads = 0
    var listFailures = 0
    var listHTTPStatus: Int?
    var retryAfter: String?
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
    fixture = ChatHTTPFixture { request in
      let path = request.url?.path ?? ""
      let writing =
        path == "/api/chat/events/catch-up"
        || path == "/api/chat-threads/\(Self.threadID)/rename"
      guard request.httpMethod == (writing ? "POST" : "GET") else {
        throw URLError(.unsupportedURL)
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
          return (value.title, failing, value.listHTTPStatus, value.retryAfter)
        }
        if result.1 {
          if let status = result.2 {
            var headers = ["Content-Type": "application/json"]
            if let retryAfter = result.3 { headers["Retry-After"] = retryAfter }
            return ChatHTTPResponse(
              status: status, body: #"{"error":{"message":"Temporarily unavailable"}}"#,
              headers: headers)
          }
          throw URLError(.networkConnectionLost)
        }
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[{"id":"\(Self.threadID)",\
            "title":"\(result.0)","sortAt":"\(Self.date)","createdAt":"\(Self.date)",\
            "updatedAt":"\(Self.date)"}],"latestEventId":null,"latestSeqId":null}
            """)
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/chat/events/catch-up":
        return ChatHTTPResponse(body: #"{"events":{},"notFoundThreads":[]}"#)
      case "/api/indicators":
        return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
      case "/api/chat-threads/\(Self.threadID)/event-snapshot":
        return ChatHTTPResponse(
          status: 404,
          body: #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#)
      case "/api/chat-threads/\(Self.threadID)/event-rows":
        let after =
          Int(
            URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?
              .queryItems?.first { $0.name == "sinceSeqId" }?.value ?? "0") ?? 0
        let messages = state.value.withLock { $0.messages }
        let rows = messages.enumerated().filter { $0.offset + 1 > after }.map { index, text in
          """
          {"id":"61000000-0000-4000-8000-\(String(format: "%012d", index + 1))",\
          "chatThreadId":"\(Self.threadID)","runId":null,"revokesEventId":null,\
          "contextType":null,"contextId":null,"runEventSequenceNumber":null,"runEventId":null,\
          "seqId":\(index + 1),"createdAt":"\(Self.date)","eventType":"output.message",\
          "payload":{"content":"\(text)"}}
          """
        }
        return ChatHTTPResponse(
          body: """
            {"rows":[\(rows.joined(separator: ","))],"cursor":{\
            "lastEventId":"61000000-0000-4000-8000-\(String(format: "%012d", messages.count))",\
            "lastSeqId":\(messages.count)},"hasMore":false}
            """)
      case "/api/chat-threads/\(Self.threadID)":
        return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
      case "/api/chat-threads/\(Self.threadID)/rename":
        let offline = state.value.withLock {
          $0.renameRequests += 1
          return $0.renameOffline
        }
        if offline { throw URLError(.networkConnectionLost) }
        return ChatHTTPResponse(body: "{}")
      default:
        throw URLError(.unsupportedURL)
      }
    }
  }

  @MainActor
  func workspace(
    sleep: @escaping @Sendable (Duration) async throws -> Void
  ) -> WorkspaceStore {
    WorkspaceStore(client: fixture.client, webURL: fixture.baseURL, readRetrySleep: sleep)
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

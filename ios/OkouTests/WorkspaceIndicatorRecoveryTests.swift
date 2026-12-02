import ChatData
import ChatDataTestSupport
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceIndicatorRecoveryTests: XCTestCase {
  func testStartupAndInitialSubscriptionsShareOneIndicatorRead() async throws {
    let deadline = ModelResponseGate()
    let releaseToken = ModelResponseGate()
    let waiting = expectation(description: "Startup indicators await the initial subscriptions")
    let fixture = try ModelRecoveryFixture(
      bootstrap: WorkspaceReadBootstrap(),
      indicatorsBootstrap: WorkspaceReadBootstrap {
        waiting.fulfill()
        await deadline.wait()
      },
      beforeRealtimeToken: { await releaseToken.wait() },
      indicators: { _ in Self.indicatorResponse("active") })
    let startup = Task { try await fixture.start(loadModels: false) }
    addTeardownBlock { @MainActor in
      startup.cancel()
      releaseToken.open()
      deadline.open()
      await fixture.close()
      _ = await startup.result
    }

    await fulfillment(of: [waiting], timeout: 3)
    releaseToken.open()
    try await startup.value
    try await waitForBusinessResult { fixture.workspace.connectionStatus == .connected }
    await fixture.workspace.resumePendingRefresh()?.value

    XCTAssertEqual(fixture.workspace.list.threads.first?.indicator, .active)
    XCTAssertEqual(fixture.indicatorReads, 1)
  }

  func testDeadlineReadInFlightStillCatchesUpAfterLateSubscriptions() async throws {
    let releaseToken = ModelResponseGate()
    let releaseRead = ModelResponseGate()
    let reading = expectation(description: "The deadline releases indicators before attachment")
    let remote = Mutex((reads: 0, state: "active"))
    let fixture = try ModelRecoveryFixture(
      bootstrap: WorkspaceReadBootstrap(),
      indicatorsBootstrap: WorkspaceReadBootstrap(waitForTimeout: {}),
      beforeRealtimeToken: { await releaseToken.wait() },
      indicators: { _ in
        let (read, state) = remote.withLock {
          $0.reads += 1
          return ($0.reads, $0.state)
        }
        if read == 1 {
          reading.fulfill()
          await releaseRead.wait()
        }
        return Self.indicatorResponse(state)
      })
    let startup = Task { try await fixture.start(loadModels: false) }
    addTeardownBlock { @MainActor in
      startup.cancel()
      releaseToken.open()
      releaseRead.open()
      await fixture.close()
      _ = await startup.result
    }

    await fulfillment(of: [reading], timeout: 3)
    remote.withLock { $0.state = "unread" }
    releaseToken.open()
    try await waitForBusinessResult { fixture.workspace.connectionStatus == .connected }
    releaseRead.open()
    try await startup.value
    await fixture.workspace.resumePendingRefresh()?.value

    XCTAssertTrue(fixture.workspace.list.hasUnreadThreads)
    XCTAssertEqual(fixture.indicatorReads, 2)
  }

  func testReadCursorRefreshReleasesIndicatorsWaitingForSubscriptions() async throws {
    let deadline = ModelResponseGate()
    let waiting = expectation(description: "Startup indicators are waiting for subscriptions")
    let fixture = WorkspaceStartupFixture(indicators: { _ in Self.indicatorResponse("unread") })
    let workspace = fixture.workspace(
      indicatorsBootstrap: WorkspaceReadBootstrap {
        waiting.fulfill()
        await deadline.wait()
      })
    let startup = Task { await workspace.refresh([.startup]) }
    addTeardownBlock { @MainActor in
      startup.cancel()
      deadline.open()
      await workspace.close().value
      await startup.value
    }
    await fulfillment(of: [waiting], timeout: 3)

    await workspace.refresh([.readCursor])
    await startup.value

    XCTAssertTrue(workspace.list.hasUnreadThreads)
  }

  func testClosingWorkspaceReleasesThePendingIndicatorBaseline() async throws {
    let deadline = ModelResponseGate()
    let waiting = expectation(description: "Startup indicators have not started HTTP")
    let fixture = WorkspaceStartupFixture()
    let workspace = fixture.workspace(
      indicatorsBootstrap: WorkspaceReadBootstrap {
        waiting.fulfill()
        await deadline.wait()
      })
    let startup = Task { await workspace.refresh([.startup]) }
    addTeardownBlock { @MainActor in
      startup.cancel()
      deadline.open()
      await workspace.close().value
      await startup.value
    }
    await fulfillment(of: [waiting], timeout: 3)

    await workspace.close().value
    await startup.value

    XCTAssertFalse(
      fixture.history.requests.values.withLock { $0.contains("GET /api/indicators") })
  }

  func testDedicatedIndicatorReadCursorAndContinuitySignalsRefreshTheirAuthoritativeState()
    async throws
  {
    let remote = Mutex("active")
    let releaseToken = ModelResponseGate()
    let tokenRequested = expectation(
      description: "Realtime token delivery is held before attachment")
    let registered = expectation(description: "The workspace channel is registered for injection")
    let fixture = try ModelRecoveryFixture(
      bootstrap: WorkspaceReadBootstrap(waitForTimeout: {}),
      indicatorsBootstrap: WorkspaceReadBootstrap(waitForTimeout: {}),
      beforeRealtimeToken: {
        tokenRequested.fulfill()
        await releaseToken.wait()
      },
      onChannelAttach: { registered.fulfill() },
      indicators: { _ in Self.indicatorResponse(remote.withLock { $0 }) })
    addTeardownBlock {
      releaseToken.open()
      await fixture.close()
    }
    try await fixture.start()
    await fulfillment(of: [tokenRequested], timeout: 3)
    XCTAssertEqual(fixture.workspace.list.threads.first?.indicator, .active)

    releaseToken.open()
    await fulfillment(of: [registered], timeout: 3)
    // Late initial subscriptions schedule a catch-up read before reporting connected.
    try await waitForBusinessResult { fixture.workspace.connectionStatus == .connected }
    await fixture.workspace.resumePendingRefresh()?.value
    XCTAssertEqual(fixture.workspace.list.threads.first?.indicator, .active)
    let initial = fixture.http.history.requests.values.withLock { $0 }
    let indicatorReads = initial.filter { $0 == "GET /api/indicators" }.count
    let listReads = initial.filter { $0 == "GET /api/chat-threads/events" }.count

    remote.withLock { $0 = "unread" }
    try fixture.server.notify("chatIndicatorsChanged", channel: fixture.channel)
    try await waitForBusinessResult(
      watching: fixture.workspace.list.threadsValue, in: fixture.workspace.graph
    ) { fixture.workspace.list.hasUnreadThreads }

    remote.withLock { $0 = "none" }
    try fixture.server.notify("chatThreadReadCursorUpdated", channel: fixture.channel)
    try await waitForBusinessResult(
      watching: fixture.workspace.list.threadsValue, in: fixture.workspace.graph
    ) { !fixture.workspace.list.hasUnreadThreads }
    XCTAssertEqual(
      fixture.http.history.requests.values.withLock {
        $0.filter { $0 == "GET /api/chat-threads/events" }.count
      }, listReads)

    remote.withLock { $0 = "active" }
    try fixture.server.attached(fixture.channel)
    try await waitForBusinessResult(
      watching: fixture.workspace.list.threadsValue, in: fixture.workspace.graph
    ) {
      fixture.workspace.list.threads.first?.indicator == .active
    }
    XCTAssertEqual(
      fixture.http.history.requests.values.withLock {
        $0.filter { $0 == "GET /api/indicators" }.count
      }, indicatorReads + 3)
  }

  private nonisolated static func indicatorResponse(_ state: String) -> ChatHTTPResponse {
    let thread = ConversationHistoryFixture.threadID
    let threads = state == "none" ? "{}" : "{\"\(thread)\":\"\(state)\"}"
    let unread = state == "unread"
    return ChatHTTPResponse(
      body: """
        {"threads":\(threads),\
        "unreadAt":\(unread ? "{\"\(thread)\":\"2026-11-13T00:00:00Z\"}" : "{}")}
        """)
  }
}

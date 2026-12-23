import ChatData
import ChatDataTestSupport
import ChatDomain
import Observation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatSearchUnreadTests: XCTestCase {
  func testBulkReadBlocksConcurrentChangesAndRecoversAfterFailure() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.prepareWorkspaceComposer()
    await store.refresh()
    let otherThread = try XCTUnwrap(
      store.list.threads.first { $0.id == SearchUnreadFixture.id(2) })
    let started = expectation(description: "Bulk read reached the API")
    let gate = HTTPResponseGate()
    defer { gate.open() }
    fixture.state.value.withLock {
      $0.failWrites = true
      $0.bulkReadGate = gate
      $0.bulkReadStarted = { started.fulfill() }
    }
    let pending = Task { await store.list.markAllRead() }
    await fulfillment(of: [started], timeout: 2)
    XCTAssertTrue(store.list.markingAllRead)
    await store.list.markAllRead()
    await store.setRead(otherThread, read: true)
    gate.open()
    await pending.value
    XCTAssertFalse(store.list.markingAllRead)
    XCTAssertTrue(store.list.updatingThreads.isEmpty)
    XCTAssertNotNil(store.list.error)

    fixture.state.value.withLock { $0.failWrites = false }
    await store.list.markAllRead()
    XCTAssertNil(store.list.error)
    XCTAssertFalse(store.list.markingAllRead)
    XCTAssertTrue(store.list.updatingThreads.isEmpty)
    XCTAssertFalse(store.list.threads.first { $0.id == otherThread.id }?.isUnread == true)
    XCTAssertEqual(
      store.list.threads.first { $0.id == SearchUnreadFixture.id(1) }?.indicator, .active)
  }

  func testLateReceiptCannotReadTheNextReplyUntilTheReaderReachesIt() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    let gate = HTTPResponseGate()
    defer {
      gate.open()
      await store.close().value
    }
    await store.refresh()
    store.setPhase(.active)
    store.selectChat(SearchUnreadFixture.id(1))
    store.sidebarInteraction.setOpen(false)
    let conversation = try XCTUnwrap(store.selectedConversation)
    let scrolling = ConversationScrollCoordinator(conversation: conversation)
    scrolling.activate(reduceMotion: true)
    defer { scrolling.deactivate() }
    await conversation.refresh(waitForCurrent: true)

    func display(awayFromBottom: Bool) throws {
      let rows = ConversationRowProjection(
        conversation: conversation, transcript: conversation.currentTranscript,
        window: conversation.currentWindow, isSending: false, models: nil
      ).rows
      scrolling.metricsChanged(
        ConversationCollectionMetrics(
          height: 1000, offset: awayFromBottom ? 100 : 500, isNearTop: false,
          isAwayFromBottom: awayFromBottom, readEventID: try XCTUnwrap(rows.last?.readEventID)))
    }

    let started = expectation(description: "Read of reply A reached HTTP")
    fixture.state.value.withLock {
      $0.readStarted = { started.fulfill() }
      $0.readGate = gate
    }
    try display(awayFromBottom: false)
    await fulfillment(of: [started], timeout: 3)
    fixture.state.value.withLock { $0.marker = SearchUnreadFixture.nextTimestamp }
    await store.list.refreshIndicators()
    let later = ISO8601DateFormatter().date(from: SearchUnreadFixture.nextTimestamp)
    XCTAssertEqual(conversation.thread.unreadAt, later)
    gate.open()
    await conversation.reconcileReadState()
    XCTAssertEqual(conversation.thread.unreadAt, later)

    // The server still reports the newer unread marker. Loading its rows does not read it.
    await store.refresh([.readCursor])
    XCTAssertEqual(conversation.visibleMessages.last?.text, "History message 162")
    try display(awayFromBottom: true)
    await conversation.reconcileReadState()
    XCTAssertEqual(conversation.thread.unreadAt, later)
    XCTAssertEqual(fixture.state.value.withLock { $0.readEvents }, [SearchUnreadFixture.rowID(161)])

    try display(awayFromBottom: false)
    await conversation.reconcileReadState()
    await store.list.refreshIndicators()
    XCTAssertFalse(conversation.thread.isUnread)
    XCTAssertEqual(
      fixture.state.value.withLock { $0.readEvents },
      [
        SearchUnreadFixture.rowID(161), SearchUnreadFixture.rowID(163)
      ])
  }

  func testReadReconciliationWaitsForNewHistoryRegardlessOfDeliveryOrder() async throws {
    try await assertNewDeliveryIsRead(indicatorsFirst: false)
    for refreshing in [false, true] {
      try await assertNewDeliveryIsRead(indicatorsFirst: true, residentRefresh: refreshing)
    }
  }

  func testConcurrentAndRetiredReadersCannotDuplicateAcknowledgment() async throws {
    for completion in [ReadCompletion.shared, .background] {
      try await assertNewDeliveryIsRead(indicatorsFirst: false, completion: completion)
    }
  }

  private enum ReadCompletion: Equatable { case immediate, shared, background }

  private func prepareUnreadDelivery(in store: WorkspaceStore, fixture: SearchUnreadFixture)
    async throws -> (ConversationStore, ChatThread)
  {
    await store.refresh()
    store.setPhase(.active)
    store.selectChat(SearchUnreadFixture.id(1))
    store.sidebarInteraction.setOpen(false)
    let conversation = try XCTUnwrap(store.selectedConversation)
    await conversation.refresh(waitForCurrent: true)
    conversation.didDisplayLatest(try XCTUnwrap(conversation.currentWindow.readEventID))
    await conversation.reconcileReadState()
    let thread = try XCTUnwrap(store.list.threads.first { $0.id == SearchUnreadFixture.id(1) })
    await store.setRead(thread, read: false)
    await store.refresh([.readCursor])
    XCTAssertEqual(fixture.state.value.withLock { $0.writes }, ["read", "unread"])
    return (conversation, thread)
  }

  private func assertNewDeliveryIsRead(
    indicatorsFirst: Bool, residentRefresh: Bool = false, completion: ReadCompletion = .immediate
  ) async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    addTeardownBlock { await store.close().value }
    let (conversation, thread) = try await prepareUnreadDelivery(in: store, fixture: fixture)

    // Model a display as soon as the held history reaches the screen. In the opposite
    // order, hold the display separately from the already downloaded history.
    let display = try conversation.graph.watch(conversation.window) {
      if indicatorsFirst, let eventID = conversation.currentWindow.readEventID {
        conversation.didDisplayLatest(eventID)
      }
    }
    defer { XCTAssertNoThrow(try display.cancel()) }
    let indicatorsStarted = expectation(description: "New unread indicators reached HTTP")
    let historyStarted =
      indicatorsFirst ? expectation(description: "Conversation history reached HTTP") : nil
    let gate = HTTPResponseGate()
    let heldRead = completion == .immediate ? nil : HeldRead()
    defer {
      gate.open()
      heldRead?.gate.open()
    }
    fixture.state.value.withLock {
      $0.marker = SearchUnreadFixture.nextTimestamp
      $0.indicatorsStarted = { indicatorsStarted.fulfill() }
      if indicatorsFirst {
        $0.historyGate = gate
        $0.historyStarted = { historyStarted?.fulfill() }
      } else {
        $0.indicatorsGate = gate
      }
      if let heldRead {
        $0.readGate = heldRead.gate
        $0.readStarted = { heldRead.started.fulfill() }
        $0.readCancelled = { heldRead.cancelled.fulfill() }
        $0.readFinished = { heldRead.finished.fulfill() }
      }
    }
    let resident = Task {
      if residentRefresh { await conversation.refresh() }
    }
    addTeardownBlock {
      resident.cancel()
      gate.open()
      await resident.value
    }
    if residentRefresh, let historyStarted {
      await fulfillment(of: [historyStarted], timeout: 3)
    }
    // Capture the business result at the workspace's own completion boundary, before
    // a resident refresh could conceal an early return by finishing later.
    let refresh = Task {
      await store.refresh([.readCursor])
      return fixture.state.value.withLock { $0.writes }
    }
    addTeardownBlock {
      refresh.cancel()
      gate.open()
      heldRead?.gate.open()
      _ = await refresh.value
    }
    await fulfillment(of: [indicatorsStarted], timeout: 3)
    if indicatorsFirst {
      if !residentRefresh, let historyStarted {
        await fulfillment(of: [historyStarted], timeout: 3)
      }
      await store.list.refreshIndicators()
      XCTAssertEqual(
        conversation.thread.unreadAt,
        ISO8601DateFormatter().date(from: "2026-10-19T12:01:00Z"))
    } else {
      await conversation.refresh(waitForCurrent: true)
      XCTAssertEqual(conversation.visibleMessages.last?.text, "History message 162")
      XCTAssertEqual(fixture.state.value.withLock { $0.writes }, ["read", "unread"])
      conversation.didDisplayLatest(try XCTUnwrap(conversation.currentWindow.readEventID))
    }
    gate.open()
    if let heldRead {
      await finishRead(
        heldRead, in: store, conversation: conversation, completion: completion,
        refresh: refresh)
    }
    let writesAtCompletion = await refresh.value
    if completion != .background {
      XCTAssertEqual(writesAtCompletion, ["read", "unread", "read"])
    }
    await resident.value
    XCTAssertEqual(fixture.state.value.withLock { $0.writes }, ["read", "unread", "read"])
    XCTAssertEqual(
      fixture.state.value.withLock { $0.readEvents },
      [
        SearchUnreadFixture.rowID(161), SearchUnreadFixture.rowID(163)
      ])
    XCTAssertFalse(store.list.threads.first { $0.id == thread.id }?.isUnread == true)
  }

  private struct HeldRead: Sendable {
    let gate = HTTPResponseGate()
    let started = XCTestExpectation(description: "New mark-read reached HTTP")
    let cancelled = XCTestExpectation(description: "Background cancelled mark-read")
    let finished = XCTestExpectation(description: "Retired HTTP handler finished")
  }

  private func finishRead(
    _ read: HeldRead, in store: WorkspaceStore, conversation: ConversationStore,
    completion: ReadCompletion, refresh: Task<[String], Never>
  ) async {
    await fulfillment(of: [read.started], timeout: 3)
    if completion == .shared {
      let shared = Task.immediate { await conversation.reconcileReadState() }
      read.gate.open()
      await shared.value
    } else {
      await store.list.refreshIndicators()
      store.setPhase(.background)
      await fulfillment(of: [read.cancelled], timeout: 3)
      read.gate.open()
      await fulfillment(of: [read.finished], timeout: 3)
      _ = await refresh.value
      // A retired response cannot clear the local unread state while backgrounded.
      XCTAssertTrue(store.list.threads.first { $0.id == conversation.thread.id }?.isUnread == true)
      store.setPhase(.active)
      await store.list.refreshIndicators()
      await store.refresh([.readCursor])
    }
  }

  func testLostUnreadResponseDoesNotLetAutomaticReadOverwriteServerSuccess() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.refresh()
    store.setPhase(.active)
    store.selectChat(SearchUnreadFixture.id(1))
    store.sidebarInteraction.setOpen(false)
    let reader = try XCTUnwrap(store.selectedConversation)
    await reader.refresh(waitForCurrent: true)
    reader.didDisplayLatest(try XCTUnwrap(reader.currentWindow.readEventID))
    await reader.reconcileReadState()
    let thread = try XCTUnwrap(store.list.threads.first { $0.id == SearchUnreadFixture.id(1) })
    fixture.state.value.withLock { $0.dropUnreadResponse = true }
    await store.setRead(thread, read: false)
    XCTAssertNotNil(store.list.error)
    await store.refresh([.readCursor, .history(threadID: thread.id)])
    XCTAssertTrue(store.list.threads.first { $0.id == thread.id }?.isUnread == true)
    XCTAssertEqual(fixture.state.value.withLock { $0.writes }, ["read", "unread"])
    fixture.state.value.withLock { $0.dropUnreadResponse = false }
    await store.setRead(thread, read: false)
    XCTAssertNil(store.list.error)
    XCTAssertTrue(store.list.threads.first { $0.id == thread.id }?.isUnread == true)
    XCTAssertFalse(fixture.state.value.withLock { $0.writes.dropFirst(2).contains("read") })
  }

  func testStaleIndicatorRefreshCannotUndoConfirmedRead() async throws {
    let started = expectation(description: "Old indicator request has captured unread state")
    let reconciling = expectation(
      description: "Fresh indicators requested after the stale response")
    let gate = HTTPResponseGate()
    let freshGate = HTTPResponseGate()
    let count = Mutex(0)
    let read = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      if let empty = try emptySearchResources(request) { return empty }
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/chat-threads/snapshot"):
        return ChatHTTPResponse.threadSnapshot(
          archive: """
            {"chatThreads":[{"id":"\(SearchUnreadFixture.id(1))","title":"Chat","createdAt":"\(SearchUnreadFixture.timestamp)","updatedAt":"\(SearchUnreadFixture.timestamp)","sortAt":"\(SearchUnreadFixture.timestamp)","pinnedAt":null,"renamedAt":null,"archived":false}]}
            """)
      case ("GET", "/api/chat-threads/events"):
        return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
      case ("GET", "/api/indicators"):
        let alreadyRead = read.withLock { $0 }
        let attempt = count.withLock {
          $0 += 1
          return $0
        }
        if attempt == 2 {
          started.fulfill()
          await gate.wait()
        } else if attempt == 3 {
          reconciling.fulfill()
          await freshGate.wait()
        }
        if alreadyRead {
          return ChatHTTPResponse(body: "{\"threads\":{},\"unreadAt\":{}}")
        }
        return ChatHTTPResponse(
          body:
            "{\"threads\":{\"\(SearchUnreadFixture.id(1))\":\"unread\"},\"unreadAt\":{\"\(SearchUnreadFixture.id(1))\":\"\(SearchUnreadFixture.timestamp)\"}}"
        )
      case ("POST", "/api/chat-threads/\(SearchUnreadFixture.id(1))/mark-read"):
        read.withLock { $0 = true }
        return ChatHTTPResponse(body: "{\"lastReadAt\":\"\(SearchUnreadFixture.timestamp)\"}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let store = fixture.workspace()
    addTeardownBlock { @MainActor in
      gate.open()
      freshGate.open()
      await store.close().value
      withExtendedLifetime(fixture) {}
    }
    await store.list.refresh()
    let thread = try XCTUnwrap(store.list.threads.first)
    XCTAssertTrue(thread.isUnread)
    let stale = Task { await store.list.refreshIndicators() }
    addTeardownBlock {
      stale.cancel()
      gate.open()
      freshGate.open()
      await stale.value
    }
    await fulfillment(of: [started], timeout: 2)
    let markingRead = Task { await store.setRead(thread, read: true) }
    addTeardownBlock {
      markingRead.cancel()
      gate.open()
      freshGate.open()
      await markingRead.value
    }
    // The confirmed read reaches the list while the stale indicator response is still held.
    try await waitForBusinessResult(watching: store.list.threadsValue, in: store.graph) {
      store.list.threads.first?.isUnread == false
    }
    XCTAssertFalse(try XCTUnwrap(store.list.threads.first).isUnread)
    // Release the stale response before waiting for the read operation that joins it.
    gate.open()
    await fulfillment(of: [reconciling], timeout: 2)
    // A fresh response must not conceal a stale overwrite of the confirmed read.
    XCTAssertFalse(try XCTUnwrap(store.list.threads.first).isUnread)
    freshGate.open()
    await markingRead.value
    await stale.value
    XCTAssertFalse(store.list.threads.first?.isUnread == true)
    XCTAssertNil(store.list.error)
  }
}

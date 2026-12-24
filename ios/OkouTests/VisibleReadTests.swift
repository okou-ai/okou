import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class VisibleReadTests: XCTestCase {
  private let id = SearchUnreadFixture.id(1)

  private func openChat(
    _ fixture: SearchUnreadFixture, in store: WorkspaceStore, holding gate: HTTPResponseGate
  ) async throws -> ConversationStore {
    addTeardownBlock {
      gate.open()
      await store.close().value
    }
    fixture.state.value.withLock {
      $0.firstChatActive = false
      $0.unread = [1, 2]
    }
    await store.refresh()
    store.setPhase(.active)
    store.selectChat(id)
    store.sidebarInteraction.setOpen(false)
    let conversation = try XCTUnwrap(store.selectedConversation)
    await conversation.refresh(waitForCurrent: true)
    return conversation
  }

  private func displayAndReturn(
    _ conversation: ConversationStore, in store: WorkspaceStore, fixture: SearchUnreadFixture,
    holding gate: HTTPResponseGate
  ) async throws {
    let started = expectation(description: "Displayed delivery reached mark-read")
    fixture.state.value.withLock {
      $0.readGate = gate
      $0.readStarted = { started.fulfill() }
    }
    conversation.didDisplayLatest(try XCTUnwrap(conversation.currentWindow.readEventID))
    store.sidebarInteraction.goBack()
    await fulfillment(of: [started], timeout: 3)
  }

  private func assertSidebar(
    _ store: WorkspaceStore, unread: Bool, file: StaticString = #filePath, line: UInt = #line
  ) throws {
    store.sidebar.select(.recent)
    let inbox = try store.graph.get(store.sidebar.presentation).chats
    let chat = try XCTUnwrap(inbox.threads.first { $0.id == id }, file: file, line: line)
    XCTAssertEqual(store.sidebar.row(for: chat).marks.isUnread, unread, file: file, line: line)
    XCTAssertEqual(chat.isUnread, unread, file: file, line: line)
    store.sidebar.select(.unread)
    let filtered = try store.graph.get(store.sidebar.presentation).chats
    XCTAssertEqual(filtered.threadIDs.contains(id), unread, file: file, line: line)
    XCTAssertTrue(filtered.threadIDs.contains(SearchUnreadFixture.id(2)), file: file, line: line)
  }

  func testResizingAndHidingTheListKeepTheSameReadVisitUntilDeliveryIsDisplayed() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    let gate = HTTPResponseGate()
    let reader = try await openChat(fixture, in: store, holding: gate)
    let sidebar = store.sidebarInteraction
    let visit = sidebar.visit
    sidebar.arrange(.columns)
    sidebar.toggleList()
    sidebar.arrange(.book)
    sidebar.arrange(.stack)
    sidebar.arrange(.columns)
    sidebar.toggleList()
    XCTAssertEqual(sidebar.visit, visit)
    XCTAssertTrue(sidebar.showsChat)
    try assertSidebar(store, unread: true)
    XCTAssertTrue(fixture.state.value.withLock { $0.writes.isEmpty })

    reader.didDisplayLatest(try XCTUnwrap(reader.currentWindow.readEventID))
    sidebar.arrange(.stack)
    await reader.reconcileReadState()
    try assertSidebar(store, unread: false)
    XCTAssertEqual(fixture.state.value.withLock { $0.readEvents }, [SearchUnreadFixture.rowID(161)])
  }

  func testQuickReturnClearsOnlyTheDisplayedChatBeforeTheReceiptAndAcrossRefresh() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    let gate = HTTPResponseGate()
    let reader = try await openChat(fixture, in: store, holding: gate)
    // A late display callback while the list covers the conversation is not a visible delivery.
    store.sidebarInteraction.goBack()
    reader.didDisplayLatest(try XCTUnwrap(reader.currentWindow.readEventID))
    store.sidebarInteraction.setOpen(false)
    await reader.reconcileReadState()
    try assertSidebar(store, unread: true)
    XCTAssertTrue(fixture.state.value.withLock { $0.writes.isEmpty })

    try await displayAndReturn(reader, in: store, fixture: fixture, holding: gate)
    try assertSidebar(store, unread: false)
    // Both the live indicators and the list's cache still contain the old unread marker.
    await store.list.refreshIndicators()
    await store.list.refresh(includingIndicators: false)
    try assertSidebar(store, unread: false)
    XCTAssertTrue(reader.thread.isUnread)
    gate.open()
    await reader.reconcileReadState()
    XCTAssertFalse(reader.thread.isUnread)
    XCTAssertEqual(fixture.state.value.withLock { $0.readEvents }, [SearchUnreadFixture.rowID(161)])
    await store.list.refreshIndicators()
    try assertSidebar(store, unread: false)
  }

  func testRejectedAndLostReceiptsRestoreTheDotUntilReadback() async throws {
    for committed in [false, true] {
      let fixture = SearchUnreadFixture()
      let store = fixture.workspace()
      let gate = HTTPResponseGate()
      let reader = try await openChat(fixture, in: store, holding: gate)
      try await displayAndReturn(reader, in: store, fixture: fixture, holding: gate)
      try assertSidebar(store, unread: false)
      fixture.state.value.withLock {
        $0.failNextRead = !committed
        $0.dropReadResponse = committed
      }
      gate.open()
      await reader.reconcileReadState()
      try assertSidebar(store, unread: true)
      await store.list.refreshIndicators()
      try assertSidebar(store, unread: !committed)
    }
  }

  func testUnseenReplySurvivesLateSuccessAndFailure() async throws {
    for fails in [false, true] {
      let fixture = SearchUnreadFixture()
      let store = fixture.workspace()
      let gate = HTTPResponseGate()
      let reader = try await openChat(fixture, in: store, holding: gate)
      try await displayAndReturn(reader, in: store, fixture: fixture, holding: gate)
      fixture.state.value.withLock {
        $0.marker = SearchUnreadFixture.nextTimestamp
        $0.failNextRead = fails
      }
      await store.list.refreshIndicators()
      try assertSidebar(store, unread: true)
      gate.open()
      await reader.reconcileReadState()
      try assertSidebar(store, unread: true)
      XCTAssertEqual(
        reader.thread.unreadAt, ISO8601DateFormatter().date(from: SearchUnreadFixture.nextTimestamp)
      )
    }
  }

  func testNextDisplayUpdatesTheListWhileItsWriteWaitsForThePreviousDelivery() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    let first = HTTPResponseGate()
    let reader = try await openChat(fixture, in: store, holding: first)
    try await displayAndReturn(reader, in: store, fixture: fixture, holding: first)
    fixture.state.value.withLock { $0.marker = SearchUnreadFixture.nextTimestamp }
    await store.list.refreshIndicators()
    store.sidebarInteraction.setOpen(false)
    await reader.refresh(waitForCurrent: true)
    try assertSidebar(store, unread: true)

    let second = HTTPResponseGate()
    defer { second.open() }
    let started = expectation(description: "The second delivery reached mark-read")
    fixture.state.value.withLock {
      $0.failNextRead = true
      $0.readGate = second
      $0.readStarted = { started.fulfill() }
    }
    reader.didDisplayLatest(try XCTUnwrap(reader.currentWindow.readEventID))
    store.sidebarInteraction.goBack()
    try assertSidebar(store, unread: false)
    first.open()
    await fulfillment(of: [started], timeout: 3)
    try assertSidebar(store, unread: false)
    second.open()
    await reader.reconcileReadState()
    XCTAssertEqual(fixture.state.value.withLock { $0.readEvents }, [SearchUnreadFixture.rowID(163)])
    try assertSidebar(store, unread: false)
  }

  func testManualUnreadRetiresThePendingDisplayBeforeEitherWriteFinishes() async throws {
    for fails in [false, true] {
      let fixture = SearchUnreadFixture()
      let store = fixture.workspace()
      let gate = HTTPResponseGate()
      let reader = try await openChat(fixture, in: store, holding: gate)
      try await displayAndReturn(reader, in: store, fixture: fixture, holding: gate)
      try assertSidebar(store, unread: false)
      fixture.state.value.withLock { $0.failNextRead = fails }
      let manual = Task.immediate { await store.setRead(reader.thread, read: false) }
      addTeardownBlock {
        gate.open()
        await manual.value
      }
      try assertSidebar(store, unread: true)
      gate.open()
      await manual.value
      store.sidebarInteraction.setOpen(false)
      await store.refresh([.readCursor])
      try assertSidebar(store, unread: true)
      XCTAssertEqual(
        fixture.state.value.withLock { $0.writes }, fails ? ["unread"] : ["read", "unread"])
    }
  }
}

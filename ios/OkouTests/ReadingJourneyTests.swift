import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ReadingJourneyTests: XCTestCase {
  func testEarlierMessagesExpandFromLocalHistoryWithoutAnotherRequest() async throws {
    let service = ConversationHistoryFixture(count: 42)
    let chat = service.conversation()
    defer { chat.close() }
    await chat.refresh()
    let latest = chat.visibleMessages.map(\.id)
    XCTAssertEqual(latest.last, ConversationHistoryFixture.id(42))
    XCTAssertTrue(chat.hasEarlierMessages)
    let reads = service.requests.values.withLock { $0.filter { $0.hasSuffix("/event-rows") } }
    await chat.loadEarlierMessages()
    let expanded = chat.visibleMessages.map(\.id)
    XCTAssertGreaterThan(expanded.count, latest.count)
    XCTAssertEqual(Array(expanded.suffix(latest.count)), latest)
    XCTAssertEqual(
      service.requests.values.withLock { $0.filter { $0.hasSuffix("/event-rows") } }, reads)
    chat.resetRenderWindowToLatest()
    XCTAssertEqual(chat.visibleMessages.map(\.id), latest)
  }

  func testIncomingMessagesPreserveTheReadersExpandedHistory() async throws {
    let service = ConversationHistoryFixture(count: 36)
    let chat = service.conversation()
    defer { chat.close() }
    await chat.refresh()
    await chat.loadEarlierMessages()
    let first = try XCTUnwrap(chat.visibleMessages.first)
    chat.preserveRenderWindow()
    service.appendMessage()
    await chat.refresh()
    XCTAssertEqual(chat.visibleMessages.first?.id, first.id)
    XCTAssertEqual(chat.messages.last?.id, ConversationHistoryFixture.id(37))
    XCTAssertEqual(Set(chat.messages.map(\.id)).count, 37)
  }

  func testAReopenedThreadShowsTheDurableAnswerBeforeAskingTheNetwork() async throws {
    let service = ConversationHistoryFixture(count: 8)
    let folder = CacheTestDirectory(owner: self)
    let first = service.conversation(cache: folder.cache(scope: service.http.memberScope))
    await first.refresh()
    first.close()
    let count = service.requests.values.withLock { $0.count }
    let second = service.conversation(cache: folder.cache(scope: service.http.memberScope))
    defer { second.close() }
    await second.restoreCached()
    XCTAssertEqual(second.messages.last?.id, ConversationHistoryFixture.id(8))
    XCTAssertEqual(service.requests.values.withLock { $0.count }, count)
    service.appendMessage()
    await second.refresh()
    XCTAssertEqual(second.messages.count, 9)
  }

  func testExistingTextSurvivesATemporarilyForbiddenRefresh() async throws {
    let status = Mutex(200)
    let service = ConversationHistoryFixture(count: 4, eventRowsStatus: { status.withLock { $0 } })
    let chat = service.conversation()
    defer { chat.close() }
    await chat.refresh()
    let original = chat.messages
    status.withLock { $0 = 403 }
    await chat.refresh()
    XCTAssertNotNil(chat.historySyncError)
    XCTAssertEqual(chat.messages, original)
    status.withLock { $0 = 200 }
    service.appendMessage()
    await chat.refresh()
    XCTAssertNil(chat.historySyncError)
    XCTAssertEqual(chat.messages.count, 5)
  }

  func testASuspendedOldReadCannotPublishAfterTheConversationCloses() async throws {
    let page = DraftRequest(expectation(description: "Page opened"))
    let service = ConversationHistoryFixture(
      count: 2, beforeEventRows: { _ in await page.intercept() })
    let chat = service.conversation()
    defer { page.release() }
    let refresh = Task { await chat.refresh() }
    await fulfillment(of: [page.sent], timeout: 3)
    chat.close()
    page.release()
    await refresh.value
    XCTAssertTrue(chat.messages.isEmpty)
    XCTAssertNil(chat.history)
  }

  func testAnAnswerQuoteBelongsToTheOriginalEventEvenWhenTheWordsRepeat() async throws {
    let service = ConversationHistoryFixture(count: 4)
    let chat = service.conversation()
    defer { chat.close() }
    await chat.refresh()
    let answer = try XCTUnwrap(chat.messages.last)
    let range = (answer.text as NSString).range(of: "Variable height")
    let selected = try XCTUnwrap(ChatFeedbackSelection(message: answer, range: range))
    chat.quote(selected)
    let block = try XCTUnwrap(chat.composer.editorBlocks.first(where: \.isFeedback))
    XCTAssertEqual(block.quote, "Variable height")
    chat.composer.editBlock(block.id, text: "explain")
    XCTAssertTrue(chat.composer.document.hasFeedback)
    XCTAssertEqual(chat.composer.editorBlocks.first(where: \.isFeedback)?.content.text, "explain")
    chat.composer.removeFeedback(block.id)
    XCTAssertFalse(chat.composer.document.hasFeedback)
  }

  func testQuotingAMessageThatDoesNotBelongToThisChatHasNoEffect() async throws {
    let service = ConversationHistoryFixture(count: 2)
    let other = ConversationHistoryFixture(count: 4)
    let chat = service.conversation()
    let second = other.conversation()
    defer {
      chat.close()
      second.close()
    }
    await chat.refresh()
    await second.refresh()
    let message = try XCTUnwrap(second.messages.last)
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(message: message, range: NSRange(location: 0, length: 7)))
    chat.draft = "pending"
    chat.quote(selection)
    XCTAssertFalse(chat.composer.document.hasFeedback)
    XCTAssertEqual(chat.draft, "pending")
  }

  func testResizingAndHidingTheListKeepTheSameReadVisitUntilDeliveryIsDisplayed() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    addTeardownBlock { await store.close().value }
    let id = SearchUnreadFixture.id(1)
    fixture.state.value.withLock {
      $0.firstChatActive = false
      $0.unread = [1, 2]
    }
    await store.refresh()
    store.setPhase(.active)
    let sidebar = store.sidebarInteraction
    let listVisit = sidebar.visit
    for layout in [SidebarInteraction.Layout.columns, .book, .stack] {
      sidebar.arrange(layout)
      XCTAssertTrue(sidebar.isOpen)
      XCTAssertEqual(sidebar.showsChat, layout != .stack)
      XCTAssertNil(store.selectedConversation)
      XCTAssertEqual(sidebar.visit, listVisit)
    }
    try assertSidebar(store, id: id, unread: true)
    XCTAssertTrue(fixture.state.value.withLock { $0.writes.isEmpty })

    store.selectChat(id)
    sidebar.setOpen(false)
    let reader = try XCTUnwrap(store.selectedConversation)
    await reader.refresh(waitForCurrent: true)
    let visit = sidebar.visit
    sidebar.arrange(.columns)
    sidebar.toggleList()
    sidebar.arrange(.book)
    sidebar.arrange(.stack)
    sidebar.arrange(.columns)
    sidebar.toggleList()
    XCTAssertEqual(sidebar.visit, visit)
    XCTAssertTrue(sidebar.showsChat)
    try assertSidebar(store, id: id, unread: true)
    XCTAssertTrue(fixture.state.value.withLock { $0.writes.isEmpty })

    // A late display notification from the retained chat must not mark it read
    // while For You owns the detail, even if the sidebar has been hidden.
    sidebar.arrange(.split(showingList: true))
    sidebar.openForYou()
    let deckVisit = sidebar.visit
    sidebar.arrange(.split(showingList: false))
    sidebar.arrange(.stack)
    sidebar.arrange(.split(showingList: true))
    XCTAssertTrue(sidebar.selectsForYou)
    XCTAssertEqual(sidebar.visit, deckVisit)
    let delivery = try XCTUnwrap(reader.currentWindow.readEventID)
    reader.didDisplayLatest(delivery)
    await reader.reconcileReadState()
    try assertSidebar(store, id: id, unread: true)
    XCTAssertTrue(fixture.state.value.withLock { $0.writes.isEmpty })

    sidebar.setOpen(false)
    XCTAssertFalse(sidebar.selectsForYou)
    reader.didDisplayLatest(delivery)
    sidebar.arrange(.stack)
    await reader.reconcileReadState()
    try assertSidebar(store, id: id, unread: false)
    XCTAssertEqual(fixture.state.value.withLock { $0.readEvents }, [SearchUnreadFixture.rowID(161)])
  }

  func testADeliveryOnlyBecomesReadWhenTheMatchingTerminalIsDisplayed() async throws {
    let service = SearchUnreadFixture()
    let chat = service.http.approvalConversation(threadID: SearchUnreadFixture.id(1))
    defer { chat.close() }
    await chat.refresh()
    let last = try XCTUnwrap(chat.history?.readBoundary)
    chat.didDisplayLatest(SearchUnreadFixture.rowID(160))
    await chat.reconcileReadState()
    XCTAssertTrue(service.state.value.withLock { $0.writes.isEmpty })
    chat.didDisplayLatest(last.eventID)
    await chat.reconcileReadState()
    chat.didDisplayLatest(last.eventID)
    await chat.reconcileReadState()
    XCTAssertEqual(service.state.value.withLock { $0.readEvents }, [SearchUnreadFixture.rowID(161)])
  }

  func testManualUnreadPersistsUntilTheNextVisibleDelivery() async throws {
    let fixture = SearchUnreadFixture()
    let chat = fixture.http.approvalConversation(threadID: SearchUnreadFixture.id(1))
    defer { chat.close() }
    await chat.refresh()
    chat.setAutomaticReadSuppressed(true)
    chat.didDisplayLatest(SearchUnreadFixture.rowID(161))
    await chat.reconcileReadState()
    XCTAssertTrue(fixture.state.value.withLock { $0.writes.isEmpty })
    fixture.state.value.withLock { $0.marker = SearchUnreadFixture.nextTimestamp }
    await chat.refresh()
    chat.didDisplayLatest(SearchUnreadFixture.rowID(163))
    await chat.reconcileReadState()
    XCTAssertEqual(fixture.state.value.withLock { $0.readEvents }, [SearchUnreadFixture.rowID(163)])
  }

  func testAReadFailureLeavesHistoryVisibleAndRecoverable() async throws {
    let service = SearchUnreadFixture()
    service.state.value.withLock { $0.failWrites = true }
    let chat = service.http.approvalConversation(threadID: SearchUnreadFixture.id(1))
    defer { chat.close() }
    await chat.refresh()
    let boundary = try XCTUnwrap(chat.history?.readBoundary)
    chat.didDisplayLatest(boundary.eventID)
    try await waitForBusinessResult(watching: chat) { chat.readSyncError != nil }
    XCTAssertNil(chat.historySyncError)
    XCTAssertNil(
      WorkspaceSyncFeedback.Presentation().notice(
        listFailed: false, indicatorsFailed: false,
        history: (chat.thread.id, chat.currentSyncStatus),
        hasInlineRecovery: false))
    XCTAssertEqual(chat.messages.count, 160)
    service.state.value.withLock { $0.failWrites = false }
    await chat.refresh()
    await chat.reconcileReadState()
    XCTAssertNil(chat.readSyncError)
    XCTAssertEqual(service.state.value.withLock { $0.readEvents }, [boundary.eventID])
  }

  private func assertSidebar(
    _ store: WorkspaceStore, id: String, unread: Bool, file: StaticString = #filePath,
    line: UInt = #line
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
}

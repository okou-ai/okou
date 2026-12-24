import ChatDomain
import XCTest

final class InboxPolicyTests: XCTestCase {
  private let day = Date(timeIntervalSince1970: 1_700_000_000)
  private func chat(_ id: String, rank: String? = nil) -> ChatThread {
    ChatThread(
      id: id, title: id, createdAt: day, updatedAt: day, sortAt: day,
      pinnedAt: rank == nil ? nil : day, pinOrder: rank)
  }
  func testInsertingBetweenPinnedChatsOnlyMovesTheDraggedChat() throws {
    let source = [
      chat("c", rank: "a2"), chat("a", rank: "a0"), chat("b", rank: "a1"), chat("inbox")
    ]
    let changes = try ChatThreadReplay.movePinOrder(
      source, threadID: "c", targetID: "a", placement: .after)
    XCTAssertEqual(changes.map(\.threadID), ["c"])
    XCTAssertEqual(changes.first?.pinOrder, "a0V")
    let moved = ChatThreadReplay.replay(
      snapshot: source,
      events: [
        .init(
          kind: .sortTouched, chatThreadId: "c", pinOrder: changes.first?.pinOrder,
          createdAt: day.addingTimeInterval(1))
      ])
    XCTAssertEqual(ChatThreadReplay.sidebarOrder(moved).map(\.id), ["a", "c", "b", "inbox"])
    XCTAssertEqual(try ChatThreadReplay.firstPinOrder(moved), "Zz")
  }
  func testInsertionIntoTiedRanksRepairsOnlyTheCollidingNeighborhood() throws {
    let original = [
      chat("a", rank: "a0"), chat("z", rank: "a0"), chat("b", rank: "a1"), chat("d", rank: "a2")
    ]
    let patches = try ChatThreadReplay.movePinOrder(
      original, threadID: "d", targetID: "a", placement: .before)
    let writes = patches.map {
      ChatThreadChange(
        kind: .sortTouched, chatThreadId: $0.threadID, pinOrder: $0.pinOrder,
        createdAt: day.addingTimeInterval(10))
    }
    let order = ChatThreadReplay.sidebarOrder(
      ChatThreadReplay.replay(snapshot: original, events: writes))
    XCTAssertEqual(order.map(\.id), ["z", "d", "a", "b"])
    XCTAssertEqual(order.last?.pinOrder, "a1")
    XCTAssertEqual(Set(order.compactMap(\.pinOrder)).count, 4)
    XCTAssertThrowsError(try ChatPinOrder.key(between: "a1", and: "a0"))
  }
  func testADeferredModelEditAppliesToTheRightIncarnationOfAChat() throws {
    let rows: [ChatThreadChange] = [
      .init(kind: .serviceTierUpdated, chatThreadId: "t", serviceTier: "priority", createdAt: day),
      .init(
        kind: .modelSelectionUpdated, chatThreadId: "t", selectedModel: "new",
        modelSettingsPatch: .init(model: "new", effort: "high"),
        createdAt: day.addingTimeInterval(8)),
      .init(
        kind: .created, chatThreadId: "t", title: "Fresh", selectedModel: "basic",
        modelSettings: ["basic": .init(effort: "low")], createdAt: day.addingTimeInterval(2))
    ]
    let item = try XCTUnwrap(ChatThreadReplay.replay(snapshot: [], events: rows).first)
    XCTAssertEqual(item.selectedModel, "new")
    XCTAssertEqual(item.modelSettings.mapValues(\.effort), ["basic": "low", "new": "high"])
    XCTAssertNil(item.serviceTier)
  }
  func testMuteAndArchiveCanBeReversedWithoutLosingUnreadProgress() {
    var initial = chat("news", rank: "a0")
    initial.unreadAt = day
    let muted = ChatThreadReplay.replay(
      snapshot: [initial],
      events: [
        .init(
          kind: .sortTouched, chatThreadId: "news", muted: true,
          createdAt: day.addingTimeInterval(1)),
        .init(kind: .archived, chatThreadId: "news", createdAt: day.addingTimeInterval(2))
      ])
    XCTAssertEqual(muted.first?.isArchived, true)
    XCTAssertEqual(muted.first?.isUnread, false)
    let returned = ChatThreadReplay.replay(
      snapshot: muted,
      events: [
        .init(kind: .unarchived, chatThreadId: "news", createdAt: day.addingTimeInterval(3)),
        .init(
          kind: .sortTouched, chatThreadId: "news", muted: false,
          createdAt: day.addingTimeInterval(4))
      ])
    XCTAssertEqual(returned.first?.isUnread, true)
    XCTAssertEqual(returned.first?.unreadAt, day)
    XCTAssertEqual(returned.first?.isArchived, false)
  }
  func testDeletedChatsCannotBeResurrectedByLateMetadata() {
    let changes: [ChatThreadChange] = [
      .init(kind: .deleted, chatThreadId: "gone", createdAt: day),
      .init(
        kind: .renamed, chatThreadId: "gone", title: "late", createdAt: day.addingTimeInterval(2)),
      .init(
        kind: .projectUpdated, chatThreadId: "here", projectId: "team",
        createdAt: day.addingTimeInterval(3))
    ]
    let list = ChatThreadReplay.replay(snapshot: [chat("gone"), chat("here")], events: changes)
    XCTAssertEqual(list.map(\.id), ["here"])
    XCTAssertEqual(list.first?.projectId, "team")
  }

  func testOnlyRecognizedInterruptionsOfferContinuation() {
    let deadline = ChatFailure(id: "r", runFailureReason: "execution_timeout").recovery(
      personalFramework: nil)
    XCTAssertTrue(deadline.canRetry && deadline.continues)
    let future = ChatFailure(id: "s", runFailureReason: "new_provider_limit").recovery(
      personalFramework: .claude)
    XCTAssertFalse(future.canRetry)
    XCTAssertFalse(future.continues)
    XCTAssertFalse(future.showsModelPicker)
  }
  func testWorkspaceFundsAndPersonalRateLimitsHaveDifferentRemedies() {
    let billing = ChatFailure(id: "plan", runFailureReason: "insufficient_credits")
    XCTAssertEqual(billing.billingReason, .insufficientCredits)
    XCTAssertFalse(billing.recovery(personalFramework: .codex).canRetry)
    let personal = ChatFailure(id: "personal", outputError: "You’ve hit your weekly limit")
      .recovery(personalFramework: .claude)
    XCTAssertEqual(personal.window, .weekly)
    XCTAssertEqual(personal.framework, .claude)
    XCTAssertTrue(personal.showsModelPicker)
  }
  func testAContextLimitRequiresANewChatWhileOverloadAllowsAChangeOfModel() {
    let full = ChatFailure(id: "a", runFailureReason: "context_window_exceeded").recovery(
      personalFramework: nil)
    XCTAssertEqual(full.kind, .newChat)
    XCTAssertFalse(full.canRetry)
    let busy = ChatFailure(id: "b", runFailureReason: "provider_overloaded").recovery(
      personalFramework: nil)
    XCTAssertEqual(busy.kind, .capacity)
    XCTAssertTrue(busy.canRetry && busy.showsModelPicker)
  }
}

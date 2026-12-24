import ChatDomain
import Foundation
import XCTest

final class ReplayContractTests: XCTestCase {
  private let thread = "10000000-0000-4000-8000-000000000101"

  private func date(_ t: TimeInterval) -> Date { Date(timeIntervalSince1970: t) }

  func testDraftChangesPreserveActivityAcrossSnapshotBoundaries() {
    let item = ChatThread(
      id: thread, title: "Chat", createdAt: date(1), updatedAt: date(1), sortAt: date(1))
    let saved = ChatThreadChange(
      kind: .sortTouched, chatThreadId: thread, hasDraft: true, createdAt: date(2))
    let cleared = ChatThreadChange(
      kind: .sortTouched, chatThreadId: thread, hasDraft: false, createdAt: date(3))
    let snapshot = ChatThreadReplay.replay(snapshot: [item], events: [saved])
    XCTAssertEqual(snapshot.first?.hasDraft, true)
    XCTAssertEqual(ChatThreadReplay.replay(snapshot: snapshot, events: [cleared]), [item])
  }

  func testMovingPinningAndMutingAThreadLeaveItsActivityIntactAcrossSnapshotBoundaries() throws {
    let project = UUID().uuidString
    let created = ChatThreadChange(
      kind: .created, chatThreadId: thread, title: "Roadmap", createdAt: date(1))
    let move = ChatThreadChange(
      kind: .projectUpdated, chatThreadId: thread, projectId: project, createdAt: date(2))
    let pinned = ChatThreadChange(
      kind: .pinned, chatThreadId: thread, pinOrder: "a1", createdAt: date(3))
    let head = ChatThreadReplay.replay(snapshot: [], events: [created, move, pinned])
    XCTAssertEqual(head.first?.projectId, project)
    var original = try XCTUnwrap(head.first)
    original.unreadAt = date(4)
    original.indicator = .active
    let mute = ChatThreadChange(
      kind: .sortTouched, chatThreadId: thread, muted: true, createdAt: date(5))
    let muted = try XCTUnwrap(ChatThreadReplay.replay(snapshot: [original], events: [mute]).first)
    XCTAssertTrue(muted.isMuted)
    XCTAssertFalse(muted.isUnread)
    XCTAssertEqual(muted.indicator, .active)
    XCTAssertEqual(muted.pinOrder, "a1")
    XCTAssertEqual(muted.updatedAt, original.updatedAt)
    let unmute = ChatThreadChange(
      kind: .sortTouched, chatThreadId: thread, muted: false, createdAt: date(6))
    XCTAssertEqual(ChatThreadReplay.replay(snapshot: [muted], events: [unmute]), [original])
    let tail = [
      ChatThreadChange(
        kind: .sortTouched, chatThreadId: thread, pinOrder: "a0", createdAt: date(7)),
      ChatThreadChange(
        kind: .projectUpdated, chatThreadId: thread, projectId: nil, createdAt: date(8))
    ]
    let result = ChatThreadReplay.replay(snapshot: head, events: tail)
    XCTAssertEqual(
      result, ChatThreadReplay.replay(snapshot: [], events: [created, move, pinned] + tail))
    let item = try XCTUnwrap(result.first)
    XCTAssertEqual(item.title, "Roadmap")
    XCTAssertEqual(item.sortAt, date(1))
    XCTAssertEqual(item.pinOrder, "a0")
    XCTAssertNil(item.projectId)
  }

  func testWebPinRanksAllowPrependingAndInsertionAtFractionalBoundaries() throws {
    func check(_ left: String?, _ right: String?, _ expected: String, line: UInt = #line) throws {
      XCTAssertEqual(try ChatPinOrder.key(between: left, and: right), expected, line: line)
    }
    try check(nil, nil, "a0")
    try check(nil, "a0", "Zz")
    try check("a0", nil, "a1")
    try check("a0", "a1", "a0V")
    try check("a1", "a2", "a1V")
    try check("a0V", "a1", "a0l")
    try check("Zz", "a0", "ZzV")
    try check("Zz", "a1", "a0")
    try check("bzz", nil, "c000")
    try check("a0", "a0V", "a0G")
    try check("b125", "b129", "b127")
    XCTAssertEqual(
      try ChatPinOrder.keys(between: "a0", and: "a1", count: 5), ["a08", "a0G", "a0V", "a0d", "a0l"]
    )
    XCTAssertEqual(try ChatPinOrder.keys(between: nil, and: "a0", count: 2), ["Zy", "Zz"])
    XCTAssertThrowsError(try ChatPinOrder.key(between: "a1", and: "a0"))
    XCTAssertThrowsError(try ChatPinOrder.key(between: "a10", and: nil))
  }

  func testDeferredSettingsRespectCreationTimeAndDoNotEraseOtherModels() throws {
    let host = UUID().uuidString
    let changes = [
      ChatThreadChange(
        kind: .modelSelectionUpdated, chatThreadId: thread, selectedModel: "old",
        modelSettingsPatch: .init(model: "old", effort: "low"), createdAt: date(9)),
      ChatThreadChange(
        kind: .modelSelectionUpdated, chatThreadId: thread, selectedModel: "claude-opus-4-8",
        modelSettingsPatch: .init(model: "claude-opus-4-8", effort: "extra"), createdAt: date(11)),
      ChatThreadChange(
        kind: .serviceTierUpdated, chatThreadId: thread, serviceTier: "priority",
        createdAt: date(12)),
      ChatThreadChange(
        kind: .computerUseHostUpdated, chatThreadId: thread, computerUseHostId: host,
        cloudBrowserEnabled: true, createdAt: date(13)),
      ChatThreadChange(
        kind: .created, chatThreadId: thread, selectedModel: "claude-opus-5-5",
        modelSettings: ["claude-opus-5-5": .init(effort: "high")], createdAt: date(10))
    ]
    let item = try XCTUnwrap(ChatThreadReplay.replay(snapshot: [], events: changes).first)
    XCTAssertEqual(item.selectedModel, "claude-opus-4-8")
    XCTAssertEqual(item.modelSettings["claude-opus-5-5"]?.effort, "high")
    XCTAssertEqual(item.modelSettings["claude-opus-4-8"]?.effort, "extra")
    XCTAssertNil(item.modelSettings["old"])
    XCTAssertEqual(item.serviceTier, "priority")
    XCTAssertEqual(item.computerUseHostId, host)
    XCTAssertTrue(item.cloudBrowserEnabled)
    XCTAssertEqual(item.updatedAt, date(13))
  }
}

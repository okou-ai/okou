import ChatData
import ChatDomain
import XCTest

@testable import Okou

@MainActor
final class OkouWidgetSnapshotTests: XCTestCase {
  func testEmptyWorkspaceKeepsTheAnonymousGreetings() {
    let snapshot = OkouWidgetPublishing.snapshot(
      workspaceID: "empty", threads: [], name: nil, hasDraft: { _ in false })

    XCTAssertEqual(
      snapshot,
      OkouWidgetSnapshot(
        workspaceID: "empty",
        greetings: .init(
          morning: String(localized: "Welcome back."), day: String(localized: "What's the move?"),
          evening: String(localized: "Good to see you."), night: String(localized: "Ready to roll?")
        ),
        chats: []))
  }

  func testShortListKeepsTitlesActivityAndDraftPrecedence() {
    let name = "Sam"
    let now = Date(timeIntervalSince1970: 1_800_000_000)
    let earlier = now.addingTimeInterval(-60)
    let threads = [
      ChatThread(id: "plain", title: "  Notes ", createdAt: earlier, updatedAt: now, sortAt: now),
      ChatThread(
        id: "muted", title: "✅", createdAt: earlier, updatedAt: now, sortAt: now,
        pinnedAt: earlier, indicator: .unread, isMuted: true),
      ChatThread(
        id: "working", title: "Build ⏳ report", createdAt: earlier, updatedAt: now,
        sortAt: earlier, indicator: .active, isMuted: true),
      ChatThread(
        id: "result", title: "  🚀 Launch  ", createdAt: earlier, updatedAt: now,
        sortAt: earlier, pinnedAt: now, indicator: .unread)
    ]
    let snapshot = OkouWidgetPublishing.snapshot(
      workspaceID: "workspace", threads: threads, name: name, hasDraft: { $0.id != "plain" })

    XCTAssertEqual(
      snapshot,
      OkouWidgetSnapshot(
        workspaceID: "workspace",
        greetings: .init(
          morning: String(localized: "Coffee's ready, \(name)."),
          day: String(localized: "What's the move, \(name)?"),
          evening: String(localized: "Another win today, \(name)?"),
          night: String(localized: "Saved your seat, \(name).")),
        chats: [
          .init(
            id: "result", title: "Launch", emoji: "🚀", state: .finished, isPinned: true,
            activityAt: earlier),
          .init(
            id: "working", title: "Build report", emoji: "⏳", state: .working, isPinned: false,
            activityAt: earlier),
          .init(
            id: "muted", title: "✅", emoji: "✅", state: .draft, isPinned: true, activityAt: now),
          .init(
            id: "plain", title: "Notes", emoji: nil, state: .idle, isPinned: false, activityAt: now)
        ]))
  }

  func testOlderPriorityChatsDisplaceNewerChatsAndKeepInputOrderAtTheCutoff() {
    let start = Date(timeIntervalSince1970: 1_800_000_000)
    func chat(_ id: String, _ activity: Int) -> ChatThread {
      let date = start.addingTimeInterval(TimeInterval(activity))
      return ChatThread(
        id: id, title: id, createdAt: start.addingTimeInterval(-60), updatedAt: date, sortAt: date)
    }
    var threads = (1...13).map { chat("recent-\($0)", $0) }
    var hidden = chat("hidden", 21)
    hidden.isHidden = true
    hidden.indicator = .unread
    var archived = chat("archived", 20)
    archived.isArchived = true
    archived.indicator = .active
    var pinned = chat("pin", -1)
    pinned.pinnedAt = start
    var working = chat("working", -2)
    working.indicator = .active
    working.pinnedAt = start
    var unread = chat("result", -3)
    unread.indicator = .unread
    // The two extra chats tie with recent-5 for the final slot.
    threads.insert(chat("z-first", 5), at: 0)
    threads.append(contentsOf: [chat("a-last", 5), hidden, archived, pinned, working, unread])

    let snapshot = OkouWidgetPublishing.snapshot(
      workspaceID: "workspace", threads: threads, name: "", hasDraft: { $0.id == "recent-4" })

    XCTAssertEqual(
      snapshot.chats.map(\.id),
      [
        "result", "working", "pin", "recent-13", "recent-12", "recent-11", "recent-10",
        "recent-9", "recent-8", "recent-7", "recent-6", "z-first"
      ])
  }
}

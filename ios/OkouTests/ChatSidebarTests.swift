import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatSidebarTests: XCTestCase {
  func testFiltersKeepProjectOrderArchiveBoundariesAndChatsWithoutMetadata() async throws {
    let fixture = SidebarFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.list.refresh(includingIndicators: false)
    await store.list.refreshIndicators()
    func sidebar(_ filter: ChatListFilter) throws -> ChatSidebarPresentation {
      store.sidebar.select(filter)
      return try store.graph.get(store.sidebar.presentation)
    }
    // The list arrives before Projects. All authorized live chats remain reachable.
    XCTAssertEqual(
      try sidebar(.recent).chats.threads.map { store.sidebar.row(for: $0).title },
      ["Unlisted", "On hold", "Muted", "Running", "New", "At cutoff"])
    await store.projects.activate()
    let recent = try sidebar(.recent)
    XCTAssertEqual(recent.projects.map(\.project.name), ["Launch", "History", "Empty"])
    XCTAssertEqual(recent.chats.threads.map { store.sidebar.row(for: $0).title }, ["Unlisted"])
    XCTAssertTrue(recent.hasHiddenArchivedChats)
    for group in recent.projects { store.projects.expand(group.id) }
    let state = store.projects.currentPresentation
    let history = try XCTUnwrap(recent.projects.first { $0.project.name == "History" })
    XCTAssertTrue(try XCTUnwrap(history.expandedSection(in: state)).isEmpty)

    let unread = try sidebar(.unread)
    XCTAssertEqual(unread.projects.map(\.project.name), ["Launch"])
    XCTAssertEqual(
      unread.projects.first?.expandedSection(in: state)?.threads.map {
        store.sidebar.row(for: $0).title
      }, ["New"])
    store.projects.expand(SidebarFixture.paused)
    func check(
      _ filter: ChatListFilter, projects: [String], children: [String], inbox: [String],
      line: UInt = #line
    ) throws {
      let result = try sidebar(filter)
      XCTAssertEqual(result.projects.map(\.project.name), projects, line: line)
      let expanded = store.projects.currentPresentation
      let titles = result.projects.flatMap { group in
        group.expandedSection(in: expanded)?.threads.map { store.sidebar.row(for: $0).title } ?? []
      }
      XCTAssertEqual(titles, children, line: line)
      XCTAssertEqual(
        result.chats.threads.map { store.sidebar.row(for: $0).title }, inbox, line: line)
    }
    try check(.muted, projects: ["Launch", "Paused"], children: ["Muted", "On hold"], inbox: [])
    try check(
      .archived, projects: ["History", "Paused"], children: ["Previous", "On hold"],
      inbox: ["Filed"])
  }

  func testReopeningShowsTitleEmojiMembershipAndIndicatorsReceivedWhileFolded() async throws {
    let fixture = SidebarFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    await store.projects.activate()
    await store.list.refresh(includingIndicators: false)
    await store.list.refreshIndicators()
    let initial = try store.graph.get(store.sidebar.presentation)
    let launch = try XCTUnwrap(initial.projects.first)
    XCTAssertEqual(launch.indicator, .unread)
    store.projects.toggle(launch.id)
    let opened = try XCTUnwrap(launch.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(
      opened.threads.map { store.sidebar.row(for: $0).title },
      ["Muted", "Running", "New", "At cutoff"])
    XCTAssertFalse(opened.showsStatusColumn)
    store.projects.toggle(launch.id)

    fixture.receiveChanges()
    await store.list.refresh(includingIndicators: false)
    await store.list.refreshIndicators()
    let updated = try store.graph.get(store.sidebar.presentation)
    let folded = try XCTUnwrap(updated.projects.first)
    XCTAssertNil(folded.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(folded.indicator, .active)
    XCTAssertEqual(
      updated.chats.threads.map { store.sidebar.row(for: $0).title }, ["Unlisted", "At cutoff"])
    store.projects.toggle(launch.id)
    let reopened = try XCTUnwrap(folded.expandedSection(in: store.projects.currentPresentation))
    let rows = reopened.threads.map { store.sidebar.row(for: $0) }
    XCTAssertEqual(rows.map(\.title), ["Muted", "Running", "Ready"])
    XCTAssertEqual(rows.last?.emoji, "✅")
    XCTAssertTrue(reopened.showsStatusColumn)
    XCTAssertEqual(rows.filter(\.marks.isWorking).map(\.title), ["Ready"])
    XCTAssertTrue(rows.filter(\.marks.isUnread).isEmpty)
    let moved = try XCTUnwrap(opened.threads.last)
    XCTAssertEqual(reopened.threads.map(\.id), opened.threads.dropLast().map(\.id))
    let visible = try store.graph.get(store.sidebar.presentation)
    XCTAssertEqual(visible.chats.threads.map(\.id), initial.chats.threads.map(\.id) + [moved.id])
    let project = try XCTUnwrap(visible.projects.first)
    let section = try XCTUnwrap(project.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(section.threads.map(\.id), reopened.threads.map(\.id))
  }
}

private final class SidebarFixture: Sendable {
  static let paused = id(103)
  private let changed = Mutex(false)

  @MainActor
  func workspace() -> WorkspaceStore {
    let http = ChatHTTPFixture.api { [self] request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot": return Self.projects
      case "/api/projects/events":
        return try listEventsResponse(request, path: "/api/projects/events", events: [])
      case "/api/chat-threads/snapshot": return try sidebarSnapshotLocation(request)
      case "/sidebar-threads.json" where request.url?.query == nil: return Self.chats
      case "/api/chat-threads/events":
        let events = changed.withLock { $0 } ? Self.events : []
        return try listEventsResponse(request, path: "/api/chat-threads/events", events: events)
      case "/api/indicators": return Self.indicators(changed: changed.withLock { $0 })
      default: throw URLError(.unsupportedURL)
      }
    }
    return http.workspace()
  }

  func receiveChanges() { changed.withLock { $0 = true } }

  private static func id(_ number: Int) -> String {
    "78000000-0000-4000-8000-\(String(format: "%012d", number))"
  }

  private static let cutoff = "2026-11-10T00:00:00Z"
  private static let later = "2026-11-12T00:00:00Z"

  private static var projects: ChatHTTPResponse {
    func project(_ number: Int, _ name: String, extra: String = "") -> String {
      """
      {"id":"\(id(number))","name":"\(name)","sortOrder":"a\(number - 100)",
       "createdAt":"2026-11-01T00:00:00Z","updatedAt":"\(cutoff)"\(extra)}
      """
    }
    let records = [
      project(104, "Empty"), project(102, "History"),
      project(103, "Paused", extra: ",\"archived\":true,\"lastArchivedAt\":\"\(cutoff)\""),
      project(101, "Launch", extra: ",\"lastArchivedAt\":\"\(cutoff)\"")
    ]
    return ChatHTTPResponse(
      body: """
        {"projects":[\(records.joined(separator: ","))],"latestSeqId":0,"latestEventId":null}
        """)
  }

  private static var chats: ChatHTTPResponse {
    func chat(
      _ number: Int, _ title: String, _ project: Int?, archived: Bool = false, muted: Bool = false
    ) -> String {
      let parent = project.map { "\"\(id($0))\"" } ?? "null"
      return """
        {"id":"\(id(number))","title":"\(title)","projectId":\(parent),
        "createdAt":"\(cutoff)","updatedAt":"\(later)","sortAt":"2026-11-11T00:0\(number):00Z",
        "pinnedAt":null,"renamedAt":null,"archived":\(archived),"muted":\(muted)}
        """
    }
    let records = [
      chat(1, "At cutoff", 101), chat(2, "New", 101), chat(3, "Running", 101),
      chat(4, "Muted", 101, muted: true), chat(5, "Previous", 102, archived: true),
      chat(6, "On hold", 103, muted: true), chat(7, "Unlisted", 105),
      chat(8, "Filed", nil, archived: true)
    ]
    return ChatHTTPResponse(
      body: """
        {"chatThreads":[\(records.joined(separator: ","))]}
        """)
  }

  private static var events: [String] {
    [
      """
      {"id":"\(id(201))","seqId":1,"kind":"renamed","chatThreadId":"\(id(2))",
       "title":"✅ Ready","createdAt":"\(later)"}
      """,
      """
      {"id":"\(id(202))","seqId":2,"kind":"project_updated","chatThreadId":"\(id(1))",
       "projectId":null,"title":null,"createdAt":"\(later)"}
      """
    ]
  }

  private static func indicators(changed: Bool) -> ChatHTTPResponse {
    if changed {
      return ChatHTTPResponse(
        body: """
          {"threads":{"\(id(2))":"active","\(id(4))":"unread"},"unreadAt":{"\(id(4))":"\(later)"}}
          """)
    }
    return ChatHTTPResponse(
      body: """
        {"threads":{"\(id(1))":"unread","\(id(2))":"unread","\(id(3))":"active"},
         "unreadAt":{"\(id(1))":"\(cutoff)","\(id(2))":"\(later)"}}
        """)
  }
}

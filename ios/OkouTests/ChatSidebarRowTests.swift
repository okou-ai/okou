import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatSidebarRowTests: XCTestCase {
  func testOffscreenRenameKeepsInboxAlignedWhenAnotherChatStartsRunning() async throws {
    try await checkOffscreenRename(projectID: nil)
  }

  func testOffscreenRenameKeepsExpandedProjectAlignedWhenAnotherChatStartsRunning() async throws {
    try await checkOffscreenRename(projectID: storeEventID(100))
  }

  private func checkOffscreenRename(projectID: String?) async throws {
    let lastID = storeEventID(1)
    let fourthID = storeEventID(37)
    let events = Mutex<[String]>([])
    let store = workspaceStoreFixture { request in
      switch request.url?.path {
      case "/api/projects/snapshot":
        guard let projectID else { throw URLError(.unsupportedURL) }
        return try sidebarProjectSnapshot(request, id: projectID)
      case "/api/projects/events":
        return try listEventsResponse(request, path: "/api/projects/events", events: [])
      case "/api/chat-threads/snapshot": return try sidebarSnapshotLocation(request)
      case "/sidebar-threads.json":
        return try sidebarThreadSnapshot(
          request, projectID: projectID, titles: (1...40).map { "Chat \($0)" })
      case "/api/chat-threads/events":
        return try listEventsResponse(
          request, path: "/api/chat-threads/events", events: events.withLock { $0 })
      case "/api/indicators":
        return ChatHTTPResponse(body: #"{"threads":{"\#(fourthID)":"active"},"unreadAt":{}}"#)
      default: throw URLError(.unsupportedURL)
      }
    }.workspace()
    defer { await store.close().value }
    func section() throws -> ChatSidebarPresentation.Section {
      let sidebar = try store.graph.get(store.sidebar.presentation)
      if let projectID {
        let group = try XCTUnwrap(sidebar.projects.first { $0.id == projectID })
        return try XCTUnwrap(group.expandedSection(in: store.projects.currentPresentation))
      }
      return sidebar.chats
    }

    if let projectID {
      await store.projects.activate()
      store.projects.expand(projectID)
    }
    await store.list.refresh(includingIndicators: false)
    XCTAssertFalse(try section().showsStatusColumn)

    // The leading space and modifier form one Character until title whitespace is trimmed.
    let title = " \u{1F3FB} abc"
    let rename = """
      {"id":"\(storeEventID(101))","seqId":1,"kind":"renamed","chatThreadId":"\(lastID)",
       "title":"\(title)","createdAt":"2026-10-02T00:00:00Z"}
      """
    events.withLock { $0.append(rename) }
    await store.list.refresh(includingIndicators: false)
    let renamed = try section()
    XCTAssertFalse(renamed.threads.contains { $0.indicator == .active })
    XCTAssertTrue(renamed.showsStatusColumn)
    let last = try XCTUnwrap(renamed.threads.last)
    XCTAssertEqual(last.id, lastID)
    XCTAssertEqual(last.title, title)
    let row = store.sidebar.row(for: last)
    XCTAssertEqual(row.emoji, "\u{1F3FB}")
    XCTAssertEqual(row.title, "abc")
    XCTAssertTrue(renamed.showsStatusColumn)

    await store.list.refreshIndicators()
    let updated = try section()
    XCTAssertEqual(updated.threadIDs, renamed.threadIDs)
    XCTAssertEqual(updated.threads.last?.title, title)
    let fourth = try XCTUnwrap(updated.threads.dropFirst(3).first)
    XCTAssertEqual(fourth.id, fourthID)
    XCTAssertTrue(store.sidebar.row(for: fourth).marks.isWorking)
    XCTAssertTrue(updated.showsStatusColumn)
  }

  func testOffscreenMarksAndReadActionsFollowMembershipAcrossFilters() async throws {
    let fixture = SearchUnreadFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    let id = SearchUnreadFixture.id
    func chats() throws -> ChatSidebarPresentation.Section {
      try store.graph.get(store.sidebar.presentation).chats
    }

    await store.list.refresh(includingIndicators: false)
    let initial = try chats()
    XCTAssertFalse(initial.showsStatusColumn)
    XCTAssertFalse(try store.graph.get(store.list.hasUnreadForMarkAll))
    let first = try XCTUnwrap(initial.threads.first)
    XCTAssertEqual(store.sidebar.row(for: first).title, "Chat 40")

    await store.list.refreshIndicators()
    let updated = try chats()
    XCTAssertEqual(updated.threadIDs, initial.threadIDs)
    let last = try XCTUnwrap(updated.threads.last)
    let running = store.sidebar.row(for: last)
    XCTAssertEqual(running.title, "Chat 1")
    XCTAssertTrue(running.marks.isWorking)
    XCTAssertFalse(running.marks.isUnread)
    XCTAssertTrue(last.isUnread)
    XCTAssertTrue(try store.graph.get(store.list.hasUnreadForMarkAll))
    XCTAssertEqual(store.sidebar.row(for: first).title, "Chat 40")

    store.sidebar.select(.muted)
    let muted = try XCTUnwrap(chats().threads.first)
    XCTAssertEqual(muted.id, id(3))
    XCTAssertTrue(store.sidebar.row(for: muted).marks.isMuted)
    XCTAssertFalse(store.sidebar.row(for: muted).marks.isUnread)
    store.sidebar.select(.archived)
    XCTAssertEqual(try chats().threadIDs, [id(5)])

    store.sidebar.select(.unread)
    XCTAssertEqual(try chats().threadIDs, [id(5), id(2)])
    let unread = try XCTUnwrap(chats().threads.last)
    XCTAssertTrue(store.sidebar.row(for: unread).marks.isUnread)
    // The leading swipe and the menu both act on the same chat, even after it leaves Unread.
    await store.setRead(unread, read: true)
    XCTAssertEqual(try chats().threadIDs, [id(5)])
    let menu = ChatThreadMenu(workspace: store, threadID: unread.id, moveToProject: { _ in })
    await menu.perform(.markUnread)
    XCTAssertEqual(try chats().threadIDs, [id(5), id(2)])
    XCTAssertEqual(fixture.state.value.withLock { $0.writes }, ["read", "unread"])
    store.sidebar.select(.recent)
    XCTAssertEqual(try chats().threadIDs, initial.threadIDs)
  }

  func testMenuPreviewAndSelectionFollowTheRenamedChatWhenAPinChangesItsPosition() async throws {
    let fixture = ThreadActionsFixture()
    let store = await fixture.open()
    defer { await store.close().value }
    let id = ThreadActionsFixture.thread
    let other = ThreadActionsFixture.createdThread
    func chats() throws -> ChatSidebarPresentation.Section {
      try store.graph.get(store.sidebar.presentation).chats
    }

    fixture.remote(kind: "created", extra: #","title":"Notes #1""#, threadID: other)
    await store.list.refresh()
    let initial = try chats()
    XCTAssertEqual(initial.threadIDs, [other, id])
    XCTAssertFalse(initial.showsStatusColumn)
    let original = try XCTUnwrap(initial.threads.last)
    XCTAssertEqual(store.sidebar.row(for: original).title, "Planning a useful week")
    var picked: ChatThread?
    let menu = ChatThreadMenu(
      workspace: store, threadID: original.id, moveToProject: { picked = $0 })

    fixture.remote(kind: "renamed", extra: #","title":"Plan ⚠️ for Friday""#)
    await store.list.refresh()
    let marked = try chats()
    XCTAssertEqual(marked.threadIDs, initial.threadIDs)
    XCTAssertTrue(marked.showsStatusColumn)
    let renamed = store.sidebar.row(for: try XCTUnwrap(marked.threads.last))
    XCTAssertEqual(renamed.title, "Plan for Friday")
    XCTAssertEqual(renamed.emoji, "⚠️")

    fixture.remote(kind: "pinned", extra: #","pinOrder":"a0""#)
    fixture.remote(kind: "renamed", extra: #","title":"Ready""#)
    await store.list.refresh()
    let reordered = try chats()
    XCTAssertEqual(reordered.threadIDs, [id, other])
    XCTAssertFalse(reordered.showsStatusColumn)
    let pinned = try XCTUnwrap(reordered.threads.first)
    let row = store.sidebar.row(for: pinned)
    XCTAssertTrue(row.marks.isPinned)
    XCTAssertEqual(row.title, "Ready")
    XCTAssertNil(row.emoji)
    XCTAssertEqual(menu.title, "Ready")
    await menu.perform(.moveToProject)
    XCTAssertEqual(picked, pinned)

    store.previewChat(pinned.id)
    let preview = try XCTUnwrap(store.threadPreview)
    let content = try await store.graph.get(preview.content).value
    XCTAssertEqual(
      content.messages.first?.copyText, "Help me make room for focused work this week.")
    store.dismissChatPreview(pinned.id)
    store.selectChat(pinned.id)
    XCTAssertEqual(store.selectedThreadID, id)
    XCTAssertEqual(store.selectedConversation?.thread.title, "Ready")
  }

  func testProjectAlignmentAndUnreadMembershipAfterDisclosureAndMove() async throws {
    let fixture = ProjectRowFixture()
    let store = fixture.workspace()
    defer { await store.close().value }
    func sidebar() throws -> ChatSidebarPresentation {
      try store.graph.get(store.sidebar.presentation)
    }

    await store.projects.activate()
    await store.list.refresh(includingIndicators: false)
    await store.list.refreshIndicators()
    let group = try XCTUnwrap(sidebar().projects.first)
    XCTAssertEqual(group.indicator, .unread)
    store.projects.expand(group.id)
    let opened = try XCTUnwrap(group.expandedSection(in: store.projects.currentPresentation))
    XCTAssertTrue(opened.showsStatusColumn)
    XCTAssertTrue(opened.threads.contains { store.sidebar.row(for: $0).marks.isUnread })
    XCTAssertTrue(opened.threads.contains { store.sidebar.row(for: $0).marks.isWorking })
    let first = try XCTUnwrap(opened.threads.first)
    XCTAssertEqual(store.sidebar.row(for: first).title, "Note 48")
    store.projects.toggle(group.id)

    store.sidebar.select(.unread)
    store.projects.expand(group.id)
    let unread = try XCTUnwrap(
      sidebar().projects.first?.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(unread.threads.map(\.id), [storeEventID(1)])
    XCTAssertTrue(store.sidebar.row(for: try XCTUnwrap(unread.threads.first)).marks.isUnread)
    store.projects.toggle(group.id)
    fixture.markRead()
    await store.list.refreshIndicators()
    XCTAssertTrue(try sidebar().isEmpty)
    XCTAssertFalse(try store.graph.get(store.list.hasUnreadForMarkAll))
    store.sidebar.select(.recent)
    let read = try sidebar()
    XCTAssertEqual(read.projects.first?.indicator, .active)
    XCTAssertNil(read.projects.first?.expandedSection(in: store.projects.currentPresentation))
    store.projects.expand(group.id)
    let markedRead = try XCTUnwrap(
      read.projects.first?.expandedSection(in: store.projects.currentPresentation))
    XCTAssertEqual(markedRead.threads.map(\.id), opened.threads.map(\.id))
    XCTAssertTrue(markedRead.threads.contains { store.sidebar.row(for: $0).marks.isWorking })
    XCTAssertFalse(markedRead.threads.contains { store.sidebar.row(for: $0).marks.isUnread })
    store.projects.toggle(group.id)

    fixture.moveOut()
    await store.list.refresh(includingIndicators: false)
    store.projects.expand(group.id)
    let updated = try sidebar()
    let reopened = try XCTUnwrap(
      updated.projects.first?.expandedSection(in: store.projects.currentPresentation))
    XCTAssertFalse(reopened.showsStatusColumn)
    XCTAssertEqual(reopened.threadIDs, Array(opened.threadIDs.dropLast()))
    let moved = try XCTUnwrap(updated.chats.threads.first)
    XCTAssertEqual(moved.id, storeEventID(1))
    XCTAssertNil(moved.projectId)
    let row = store.sidebar.row(for: moved)
    XCTAssertEqual(row.emoji, "👩🏽‍💻")
    XCTAssertEqual(row.title, "Note 1")

    let second = workspaceStoreFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        return threadSnapshot(title: "Different workspace", threadIDs: [moved.id])
      case "/api/chat-threads/events":
        return try listEventsResponse(
          request, path: "/api/chat-threads/events", events: [])
      default: throw URLError(.unsupportedURL)
      }
    }.workspace()
    defer { await second.close().value }
    await second.list.refresh(includingIndicators: false)
    let chats = try second.graph.get(second.sidebar.presentation).chats
    XCTAssertFalse(chats.showsStatusColumn)
    let current = second.sidebar.row(for: try XCTUnwrap(chats.threads.first))
    XCTAssertEqual(current.title, "Different workspace")
    XCTAssertNil(current.emoji)
    XCTAssertEqual(store.sidebar.row(for: moved).emoji, "👩🏽‍💻")
  }
}

private func sidebarProjectSnapshot(_ request: URLRequest, id: String) throws -> ChatHTTPResponse {
  guard matchesChatRequest(request, method: "GET", path: "/api/projects/snapshot")
  else { throw URLError(.unsupportedURL) }
  return ChatHTTPResponse(
    body: """
      {"projects":[{"id":"\(id)","name":"Launch","sortOrder":"a0",
       "createdAt":"\(storeDate)","updatedAt":"\(storeDate)","lastArchivedAt":"\(storeDate)"}],
       "latestSeqId":0,"latestEventId":null}
      """)
}

func sidebarSnapshotLocation(_ request: URLRequest) throws -> ChatHTTPResponse {
  try requireListSnapshotRead(request)
  let host = try XCTUnwrap(request.url?.host)
  return ChatHTTPResponse(
    body: """
      {"url":"https://\(host)/sidebar-threads.json","expiresInSeconds":60,
       "latestEventId":null,"latestSeqId":null}
      """)
}

private func sidebarThreadSnapshot(
  _ request: URLRequest, projectID: String?, titles: [String]
) throws -> ChatHTTPResponse {
  guard matchesChatRequest(request, method: "GET", path: "/sidebar-threads.json")
  else { throw URLError(.unsupportedURL) }
  let encoder = JSONEncoder()
  let project = try encoder.encodeString(projectID)
  let records = try titles.enumerated().map { offset, title in
    """
    {"id":"\(storeEventID(offset + 1))","projectId":\(project),"title":\(try encoder.encodeString(title)),
     "createdAt":"\(storeDate)","updatedAt":"\(storeDate)","sortAt":"\(storeDate)",
     "pinnedAt":null,"renamedAt":null,"archived":false}
    """
  }
  return ChatHTTPResponse(
    body: """
      {"chatThreads":[\(records.joined(separator: ","))]}
      """)
}

private final class ProjectRowFixture: Sendable {
  private let unread = Mutex(true)
  private let moved = Mutex(false)

  func markRead() { unread.withLock { $0 = false } }
  func moveOut() { moved.withLock { $0 = true } }

  @MainActor
  func workspace() -> WorkspaceStore {
    let project = storeEventID(100)
    let last = storeEventID(1)
    return workspaceStoreFixture { [self] request in
      switch request.url?.path {
      case "/api/projects/snapshot":
        return try sidebarProjectSnapshot(request, id: project)
      case "/api/projects/events":
        return try listEventsResponse(request, path: "/api/projects/events", events: [])
      case "/api/chat-threads/snapshot": return try sidebarSnapshotLocation(request)
      case "/sidebar-threads.json":
        let titles = (1...48).map { "\($0 == 1 ? "👩🏽‍💻 " : "")Note \($0)" }
        return try sidebarThreadSnapshot(request, projectID: project, titles: titles)
      case "/api/chat-threads/events":
        let move = """
          {"id":"\(storeEventID(101))","seqId":1,"kind":"project_updated",
           "chatThreadId":"\(last)","projectId":null,"title":null,"createdAt":"2026-10-02T00:00:00Z"}
          """
        return try listEventsResponse(
          request, path: "/api/chat-threads/events", events: moved.withLock { $0 } ? [move] : [])
      case "/api/indicators":
        let active = storeEventID(2)
        let cutoff = storeEventID(3)
        guard unread.withLock({ $0 }) else {
          return ChatHTTPResponse(body: #"{"threads":{"\#(active)":"active"},"unreadAt":{}}"#)
        }
        return ChatHTTPResponse(
          body: """
            {"threads":{"\(active)":"active","\(last)":"unread","\(cutoff)":"unread"},
             "unreadAt":{"\(last)":"2026-10-01T00:00:00Z","\(cutoff)":"\(storeDate)"}}
            """)
      default: throw URLError(.unsupportedURL)
      }
    }.workspace()
  }
}

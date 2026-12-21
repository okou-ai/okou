import CCState
import ChatData
import ChatDomain
import Foundation

enum ChatListFilter: CaseIterable, Equatable, Sendable {
  case recent, unread, archived, muted
}

/// Pure presentation over the business owners' original confirmed inputs.
struct ChatSidebarPresentation {
  final class Section {
    let threads: [ChatThread]
    var threadIDs: [String] { threads.map(\.id) }
    var isEmpty: Bool { threads.isEmpty }

    private let rows: ChatSidebarRows
    @MainActor private(set) lazy var showsStatusColumn = threads.contains { rows.hasEmoji($0) }

    init(_ threads: [ChatThread], indices: [Int], rows: ChatSidebarRows) {
      self.threads = indices.map { threads[$0] }
      self.rows = rows
    }
  }

  final class ProjectGroup: Identifiable {
    let project: ChatProject
    let hasHiddenArchivedChats: Bool
    fileprivate let threadIDs: [String]
    fileprivate let pinnedIDs: [String]
    let indicator: ChatIndicator?
    var id: String { project.id }

    // Reuse opened rows only for this immutable snapshot. A list or filter update
    // replaces the group, while a disclosure change never invalidates the list.
    private let threads: [ChatThread]
    private let indices: [Int]
    private let rows: ChatSidebarRows
    @MainActor private lazy var section = Section(threads, indices: indices, rows: rows)

    @MainActor
    func expandedSection(in state: ChatProjectStore.Presentation) -> Section? {
      state.isExpanded(id) ? section : nil
    }

    init(_ group: ChatListContents.ProjectGroup, threads: [ChatThread], rows: ChatSidebarRows) {
      project = group.project
      hasHiddenArchivedChats = group.hasHiddenArchivedThreads
      self.threads = threads
      self.rows = rows
      indices = group.indices
      var ids: [String] = []
      ids.reserveCapacity(indices.count)
      var pins: [String] = []
      var badge: ChatIndicator?
      for index in indices {
        let thread = threads[index]
        ids.append(thread.id)
        if thread.pinnedAt != nil { pins.append(thread.id) }
        if ChatListContents.isUnread(thread) {
          badge = .unread
        } else if thread.indicator == .active && badge == nil {
          badge = .active
        }
      }
      threadIDs = ids
      pinnedIDs = pins
      indicator = badge
    }
  }

  /// The pinned chats a Move up / Move down places a pinned chat beside, in the list that
  /// shows them: a project (`projectID`), or the chats outside projects (nil).
  struct PinNeighbors: Equatable {
    let above: String?
    let below: String?
    var projectID: String?
  }

  let filter: ChatListFilter
  /// Projects oldest first, each with its pins (in their manual order) before its other chats.
  let projects: [ProjectGroup]
  /// Chats outside Projects: pins in their manual order, then the most recent activity first.
  let chats: Section
  /// The inbox leaves out archived chats outside projects; an empty inbox offers them.
  let hasHiddenArchivedChats: Bool
  var isEmpty: Bool { chats.isEmpty && projects.isEmpty }
  /// The inbox is the default list; every other filter offers the way back to it.
  var isInbox: Bool { filter == .recent }
  /// Each list's pins reorder among themselves, and only in the inbox, as on the web.
  private let reorderablePins: [(projectID: String?, ids: [String])]

  /// Membership changes animate independently of disclosure and live status updates.
  let threadRowIDs: [[String]]

  init(filter: ChatListFilter, contents: ChatListContents, rows: ChatSidebarRows) {
    self.filter = filter
    projects = contents.projects.map { ProjectGroup($0, threads: contents.threads, rows: rows) }
    chats = Section(contents.threads, indices: contents.outside, rows: rows)
    hasHiddenArchivedChats = contents.hasHiddenArchivedThreads
    threadRowIDs = projects.map(\.threadIDs) + [chats.threadIDs]
    reorderablePins =
      filter == .recent
      ? [(nil, chats.threads.filter { $0.pinnedAt != nil }.map(\.id))]
        + projects.map { ($0.id, $0.pinnedIDs) }
      : []
  }

  func pinNeighbors(of id: String) -> PinNeighbors? {
    for list in reorderablePins {
      guard let index = list.ids.firstIndex(of: id) else { continue }
      return PinNeighbors(
        above: index > 0 ? list.ids[index - 1] : nil,
        below: index + 1 < list.ids.count ? list.ids[index + 1] : nil,
        projectID: list.projectID)
    }
    return nil
  }
}

/// One filter per workspace; no copied request phase, confirmed list or draft document.
@MainActor
final class ChatSidebarStore {
  let stateStore: CCState.Store
  private let rows = ChatSidebarRows()
  private let selection = CCState.State(ChatListFilter.recent)
  private let lifetime = CCState.State(true)
  private let selectFilter: Command<Bool, ChatListFilter>
  private let didChangeFilter: @MainActor () -> Void
  private let retire: Command<Void, Void>
  let filterValue: Computed<ChatListFilter>
  let contents: Computed<ChatListContents>
  let presentation: Computed<ChatSidebarPresentation>
  let hasUnreadThreads: Computed<Bool>

  init(
    store: CCState.Store, threads: Signal<[ChatThread]>,
    projects: Signal<[ChatProject]>, didChangeFilter: @escaping @MainActor () -> Void = {}
  ) {
    self.didChangeFilter = didChangeFilter
    stateStore = store
    let selection = selection
    filterValue = Computed { get in try get(selection) }
    let lifetime = lifetime
    selectFilter = Command { context, value in
      guard try context.get(lifetime), try context.get(selection) != value else { return false }
      try context.set(selection, value)
      return true
    }
    retire = Command { context in
      guard try context.get(lifetime) else { return }
      try context.set(lifetime, false)
    }
    let contents = Computed<ChatListContents> { get in
      guard try get(lifetime) else { throw CancellationError() }
      let threads = try get(threads)
      return try ChatListContents(
        projects: get(projects), threads: threads, filter: get(selection))
    }
    self.contents = contents
    hasUnreadThreads = Computed { get in
      guard try get(lifetime) else { throw CancellationError() }
      return try ChatListContents.hasUnreadThreads(projects: get(projects), threads: get(threads))
    }
    let rows = rows
    presentation = Computed { get in
      let contents = try get(contents)
      rows.reconcile(contents.threads)
      return try ChatSidebarPresentation(filter: get(selection), contents: contents, rows: rows)
    }
  }

  func row(for thread: ChatThread) -> ChatSidebarRows.Row {
    rows.row(for: thread)
  }

  var filter: ChatListFilter {
    do { return try stateStore.get(selection) } catch {
      preconditionFailure("Cannot read the local sidebar filter: \(error)")
    }
  }

  func select(_ filter: ChatListFilter) {
    do {
      if try stateStore.set(selectFilter, filter) { didChangeFilter() }
    } catch {
      preconditionFailure("Cannot select the local sidebar filter: \(error)")
    }
  }

  func close() {
    rows.reconcile([])
    do { try stateStore.set(retire) } catch {
      preconditionFailure("Cannot retire the local sidebar graph: \(error)")
    }
  }
}

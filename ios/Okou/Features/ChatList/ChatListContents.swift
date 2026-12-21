import ChatData
import ChatDomain

/// Groups a member's chats by Project and keeps ungrouped chats in the inbox.
struct ChatListContents {
  struct ProjectGroup {
    let project: ChatProject
    var indices: [Int] = []
    /// The inbox leaves out archived chats this Project holds.
    var hasHiddenArchivedThreads = false
  }

  /// All indices refer to this immutable, already ordered snapshot.
  let threads: [ChatThread]
  let projects: [ProjectGroup]
  let outside: [Int]
  /// The inbox leaves out archived chats outside Projects.
  let hasHiddenArchivedThreads: Bool

  static func hasUnreadThreads(projects: [ChatProject], threads: [ChatThread]) -> Bool {
    let byID = Dictionary(uniqueKeysWithValues: projects.map { ($0.id, $0) })
    return threads.contains { thread in
      isUnread(thread) && !thread.isArchived
        && projectAllowsUnread(thread, thread.projectId.flatMap { byID[$0] })
    }
  }

  static func isUnread(_ thread: ChatThread) -> Bool {
    !thread.isMuted && thread.indicator == .unread
  }

  private static func projectAllowsUnread(_ thread: ChatThread, _ project: ChatProject?) -> Bool {
    if project?.isArchived == true { return false }
    guard let cutoff = project?.lastArchivedAt else { return true }
    return thread.unreadAt.map { $0 > cutoff } ?? false
  }

  init(
    projects: [ChatProject], threads: [ChatThread],
    filter: ChatListFilter
  ) {
    self.threads = threads
    let ordered = projects.sorted(by: ChatProject.isOrderedBefore)
    let byID = Dictionary(uniqueKeysWithValues: ordered.indices.map { (ordered[$0].id, $0) })
    var groups = ordered.map { ProjectGroup(project: $0) }
    var outside: [Int] = []
    var hasHiddenArchives = filter == .recent && projects.contains(where: \.isArchived)

    for (index, thread) in threads.enumerated() {
      // Keep authorized chats outside groups until their Project metadata arrives.
      let groupIndex = thread.projectId.flatMap { byID[$0] }
      let project = groupIndex.map { ordered[$0] }
      switch filter {
      case .recent:
        if project?.isArchived == true { continue }
        if thread.isArchived {
          if let groupIndex {
            groups[groupIndex].hasHiddenArchivedThreads = true
          } else {
            hasHiddenArchives = true
          }
          continue
        }
      case .unread:
        guard Self.isUnread(thread), Self.projectAllowsUnread(thread, project) else { continue }
      case .muted:
        guard thread.isMuted else { continue }
      case .archived:
        guard thread.isArchived || project?.isArchived == true else { continue }
      }
      if let groupIndex {
        groups[groupIndex].indices.append(index)
      } else {
        outside.append(index)
      }
    }

    self.projects = groups.filter { group in
      if filter == .recent { return !group.project.isArchived }
      return !group.indices.isEmpty || (filter == .archived && group.project.isArchived)
    }
    self.outside = outside
    hasHiddenArchivedThreads = hasHiddenArchives
  }
}

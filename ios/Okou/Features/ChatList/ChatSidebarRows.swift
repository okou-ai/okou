import ChatDomain

/// Only display values are reusable. Selection, previews and actions take the current
/// thread directly from the list, including when all its visible fields are unchanged.
@MainActor
final class ChatSidebarRows {
  struct Marks: Equatable {
    let isWorking: Bool
    let isUnread: Bool
    let isMuted: Bool
    let isPinned: Bool

    init(_ thread: ChatThread) {
      isWorking = thread.indicator == .active
      isUnread = !thread.isMuted && thread.indicator == .unread
      isMuted = thread.isMuted
      isPinned = thread.pinnedAt != nil
    }
  }

  final class Row {
    let title: String
    let emoji: String?
    let marks: Marks

    init(_ thread: ChatThread, marks: Marks, reusing previous: Row?) {
      if let previous {
        title = previous.title
        emoji = previous.emoji
      } else {
        let parts = thread.titleParts
        title = parts.text
        emoji = parts.emoji
      }
      self.marks = marks
    }
  }

  private struct Entry {
    let title: String
    var hasEmoji: Bool?
    var row: Row?
  }

  private var entries: [String: Entry] = [:]

  /// Limit reuse to the workspace's current IDs and titles, independent of position,
  /// filter or project. A departing cell must not put a retired title back.
  func reconcile(_ threads: [ChatThread]) {
    if entries.count == threads.count,
      threads.allSatisfy({ entries[$0.id]?.title == $0.title })
    {
      return
    }
    var next: [String: Entry] = [:]
    next.reserveCapacity(threads.count)
    for thread in threads {
      let entry = entries[thread.id]
      next[thread.id] = entry?.title == thread.title ? entry : Entry(title: thread.title)
    }
    entries = next
  }

  func hasEmoji(_ thread: ChatThread) -> Bool {
    guard let entry = entries[thread.id], entry.title == thread.title else {
      return thread.hasTitleEmoji
    }
    if let present = entry.hasEmoji { return present }
    let present = thread.hasTitleEmoji
    entries[thread.id]?.hasEmoji = present
    return present
  }

  func row(for thread: ChatThread) -> Row {
    let marks = Marks(thread)
    guard let entry = entries[thread.id], entry.title == thread.title else {
      return Row(thread, marks: marks, reusing: nil)
    }
    if let previous = entry.row, previous.marks == marks { return previous }
    let row = Row(thread, marks: marks, reusing: entry.row)
    entries[thread.id]?.hasEmoji = row.emoji != nil
    entries[thread.id]?.row = row
    return row
  }
}

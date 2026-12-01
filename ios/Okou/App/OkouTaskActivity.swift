import ActivityKit
import Foundation

/// The one Live Activity that follows a workspace's tasks on the Lock Screen and in the Dynamic
/// Island. The App owns its content and the widget extension draws it
/// (`OkouTaskActivityWidget`). Both targets compile this file, so the two processes agree on the
/// encoded shape; a push update's `content-state` must decode as `ContentState`.
///
/// An activity whose `staleDate` passes without an update shows as possibly out of date; its
/// tasks keep the states they last had.
struct OkouTaskActivityAttributes: ActivityAttributes {
  struct Item: Codable, Hashable, Identifiable, Sendable {
    enum State: String, Codable, Sendable {
      case needsYou, working, queued, finished, failed, stopped
    }

    /// The chat thread the task runs in.
    let id: String
    let title: String
    /// The status emoji Okou put at the front of the title, as the sidebar shows it.
    let emoji: String?
    let state: State
    let startedAt: Date
    /// When a finished, failed or stopped task ended; nil while it works, waits or queues.
    let endedAt: Date?
    /// What the task is doing now, what it waits for, or how it ended.
    let detail: String?
  }

  struct ContentState: Codable, Hashable, Sendable {
    /// The tasks shown, most urgent first: waiting on the user, working, queued, failed,
    /// finished, stopped.
    let items: [Item]
    let needsYou: Int
    let working: Int
    let queued: Int
    let ended: Int
    /// When this content was produced, for an activity that has gone stale.
    let updatedAt: Date

    /// Rows that fit the Lock Screen's 160 pt.
    static let shown = 3

    init(tasks: [Item], updatedAt: Date) {
      let ordered = tasks.enumerated()
        .sorted { ($0.element.state.rank, $0.offset) < ($1.element.state.rank, $1.offset) }
        .map(\.element)
      items = Array(ordered.prefix(Self.shown))
      needsYou = tasks.count { $0.state == .needsYou }
      working = tasks.count { $0.state == .working }
      queued = tasks.count { $0.state == .queued }
      ended = tasks.count - needsYou - working - queued
      self.updatedAt = updatedAt
    }

    /// The task the Dynamic Island speaks for.
    var lead: Item? { items.first }
    var total: Int { needsYou + working + queued + ended }
  }

  let workspaceID: String
}

extension OkouTaskActivityAttributes.Item.State {
  fileprivate var rank: Int {
    switch self {
    case .needsYou: 0
    case .working: 1
    case .queued: 2
    case .failed: 3
    case .finished: 4
    case .stopped: 5
    }
  }
}

import CCStateSwiftUI
import ChatData
import ChatDomain
import Foundation
import OSLog
import Observation
import SwiftUI
import WidgetKit

private let widgetLog = Logger(subsystem: "ai.okou.ios", category: "widgets")

@MainActor
protocol StatusWidgetSystem {
  func currentKinds() async throws -> [String]
  func publish(_ snapshot: OkouWidgetSnapshot)
  func clear()
}

/// Owns the WidgetKit check for one mounted workspace, independently of chat and draft updates.
@MainActor @Observable
final class WorkspaceWidgets {
  private let system: any StatusWidgetSystem
  @ObservationIgnored private var phase: ScenePhase?
  @ObservationIgnored private var check: Task<Void, Never>?

  /// Stable while at least one widget remains. Re-adding one starts a new publication.
  private(set) var publicationID: UUID?

  init(system: any StatusWidgetSystem = OkouWidgetPublishing()) {
    self.system = system
  }

  @discardableResult
  func setPhase(_ phase: ScenePhase) -> Task<Void, Never>? {
    guard self.phase != phase else { return check }
    let starting = self.phase == nil
    self.phase = phase
    guard starting || phase == .active else {
      cancelCheck()
      return nil
    }
    // A workspace can become active while its initial check is still in flight.
    if let check { return check }
    let task = Task { [weak self, system] in
      guard !Task.isCancelled else { return }
      let enabled: Bool
      do {
        enabled = try await system.currentKinds().contains(OkouWidgetPublishing.kind)
      } catch {
        guard !Task.isCancelled else { return }
        // Only a successful lookup can rule out a widget. Retry on the next activation.
        widgetLog.error(
          "event=widgets.configurations.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code)"
        )
        enabled = true
      }
      guard let self, !Task.isCancelled else { return }
      self.check = nil
      if enabled {
        if self.publicationID == nil { self.publicationID = UUID() }
      } else {
        self.publicationID = nil
      }
    }
    check = task
    return task
  }

  func publish(_ snapshot: OkouWidgetSnapshot, for id: UUID) {
    guard publicationID == id, !Task.isCancelled else { return }
    system.publish(snapshot)
  }

  func clear() {
    cancelCheck()
    phase = nil
    publicationID = nil
    system.clear()
  }

  private func cancelCheck() {
    check?.cancel()
    check = nil
  }
}

/// Publishes the widget snapshot from the workspace's confirmed chat list. The value is derived
/// from the list on each render; the owning view writes it only when it changes.
struct OkouWidgetPublishing: StatusWidgetSystem {
  static let kind = "ai.okou.widgets.status"
  private static let limit = 12

  func currentKinds() async throws -> [String] {
    try await WidgetCenter.shared.currentConfigurations().map(\.kind)
  }

  private enum Priority: Comparable {
    case finished, working, pinned, recent

    init(_ thread: ChatThread) {
      if !thread.isMuted && thread.indicator == .unread {
        self = .finished
      } else if thread.indicator == .active {
        self = .working
      } else {
        self = thread.pinnedAt == nil ? .recent : .pinned
      }
    }
  }

  static func snapshot(
    workspaceID: String, threads: [ChatThread], name: String?, hasDraft: (String) -> Bool
  ) -> OkouWidgetSnapshot {
    // Sort lightweight indices. Swift's stable sort keeps input order for equal activity
    // within a priority, including ties at the cutoff.
    let ranked =
      threads.indices.compactMap { index -> (index: Int, priority: Priority)? in
        let thread = threads[index]
        guard !thread.isArchived, !thread.isHidden else { return nil }
        return (index, Priority(thread))
      }
      .sorted { lhs, rhs in
        if lhs.priority != rhs.priority { return lhs.priority < rhs.priority }
        return threads[lhs.index].sortAt > threads[rhs.index].sortAt
      }
    let chats = ranked.prefix(limit).map { index, priority in
      let thread = threads[index]
      let parts = thread.titleParts
      let state: OkouWidgetSnapshot.Chat.State
      switch priority {
      case .finished: state = .finished
      case .working: state = .working
      case .pinned, .recent: state = hasDraft(thread.id) ? .draft : .idle
      }
      return OkouWidgetSnapshot.Chat(
        id: thread.id, title: parts.text, emoji: parts.emoji, state: state,
        isPinned: thread.pinnedAt != nil, activityAt: thread.sortAt)
    }
    return OkouWidgetSnapshot(
      workspaceID: workspaceID, greetings: greetings(name: name), chats: chats)
  }

  /// The new-chat taglines that suit each part of the day.
  private static func greetings(name: String?) -> OkouWidgetSnapshot.Greetings {
    guard let name, !name.isEmpty else {
      return OkouWidgetSnapshot.Greetings(
        morning: NewChatTagline.text(index: 0, name: nil),
        day: NewChatTagline.text(index: 1, name: nil),
        evening: NewChatTagline.text(index: 2, name: nil),
        night: NewChatTagline.text(index: 4, name: nil))
    }
    return OkouWidgetSnapshot.Greetings(
      morning: NewChatTagline.text(index: 9, name: name),
      day: NewChatTagline.text(index: 1, name: name),
      evening: NewChatTagline.text(index: 4, name: name),
      night: NewChatTagline.text(index: 7, name: name))
  }

  func publish(_ snapshot: OkouWidgetSnapshot) {
    guard let store = OkouWidgetSnapshotStore() else { return }
    do {
      try store.write(snapshot)
      WidgetCenter.shared.reloadTimelines(ofKind: Self.kind)
    } catch {
      widgetLog.error(
        "event=widgets.snapshot.write.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
      )
    }
  }

  func clear() {
    guard let store = OkouWidgetSnapshotStore() else { return }
    do {
      try store.clear()
      WidgetCenter.shared.reloadTimelines(ofKind: Self.kind)
    } catch {
      widgetLog.error(
        "event=widgets.snapshot.clear.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
      )
    }
  }
}

/// Mount the graph readers only when needed. A newly added widget gets the current values
/// immediately on activation, even if none of the chats have changed.
struct WorkspaceWidgetUpdates: View {
  let widgets: WorkspaceWidgets
  let store: WorkspaceStore
  let workspaceID: String
  let name: String?

  var body: some View {
    if let id = widgets.publicationID {
      SelectedConversationReader(store: store) { selected in
        WorkspaceWidgetPublisher(
          store: store, selected: selected, workspaceID: workspaceID,
          name: name?.trimmingCharacters(in: .whitespacesAndNewlines)
        ) { widgets.publish($0, for: id) }
      }
      .id(id)
    }
  }
}

/// Publishes the widget snapshot. The selected chat's draft mark and the API's draft list are
/// read from the session graph, so the publisher sits under the workspace's Store provider.
private struct WorkspaceWidgetPublisher: View {
  let publish: @MainActor (OkouWidgetSnapshot) -> Void
  let store: WorkspaceStore
  let workspaceID: String
  let name: String?
  private let selectedThreadID: String?
  @ResolvedValue private var selectedDraft: Bool?
  @ResolvedValue private var listedDrafts: Set<String>?
  @ResolvedValue private var threads: [ChatThread]?

  init(
    store: WorkspaceStore, selected: ConversationStore?, workspaceID: String, name: String?,
    publish: @escaping @MainActor (OkouWidgetSnapshot) -> Void
  ) {
    self.publish = publish
    self.store = store
    self.workspaceID = workspaceID
    self.name = name
    selectedThreadID = selected?.thread.id
    _selectedDraft = ResolvedValue(
      selected?.composer.unsentContent ?? ComposerDraftSignals.noContent)
    _listedDrafts = ResolvedValue(store.listedDraftIDs)
    _threads = ResolvedValue(store.list.threadsValue)
  }

  var body: some View {
    let listed = listedDrafts
    let snapshot = OkouWidgetPublishing.snapshot(
      workspaceID: workspaceID, threads: threads ?? store.list.threads, name: name,
      hasDraft: { id in
        id == selectedThreadID ? selectedDraft == true : store.hasDraft(id, listed: listed)
      })
    Color.clear
      .frame(width: 0, height: 0)
      .task(id: snapshot) { [snapshot, publish] in publish(snapshot) }
  }
}

/// Links from a widget or control: `ai.okou.ios://widget/new`, `…/voice` and
/// `…/chat/<thread id>?workspace=<id>`. New chat and voice reuse the system entry points; a
/// chat waits for its workspace's root to open it.
@MainActor @Observable
final class OkouWidgetLinks {
  static let shared = OkouWidgetLinks()
  private(set) var requestID: UUID?
  private var pending: (threadID: String, workspaceID: String)?

  /// Returns whether the URL was a widget link.
  func receive(_ url: URL) -> Bool {
    guard url.scheme == Bundle.main.bundleIdentifier, url.host == "widget" else { return false }
    let path = url.pathComponents.filter { $0 != "/" }
    switch path.first {
    case "new":
      NewChatRequests.shared.request()
    case "voice":
      NewChatRequests.shared.request(startVoiceInput: true)
    case "chat":
      let workspace = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
        .first { $0.name == "workspace" }?.value
      if path.count == 2, UUID(uuidString: path[1]) != nil, let workspace {
        pending = (path[1], workspace)
        requestID = UUID()
      }
    default:
      break
    }
    return true
  }

  /// The chat to open in this workspace, consumed once.
  func takeChat(in workspaceID: String) -> String? {
    guard let pending, pending.workspaceID == workspaceID else { return nil }
    self.pending = nil
    return pending.threadID
  }
}

import CCState
import ChatData
import ChatDomain
import Foundation

/// The follow-up the server suggests for the conversation's latest completed user input. The
/// selected key lives in the workspace session's Store and changes only with the key itself, so a
/// refresh that keeps the key reuses its original read instead of requesting it again. The read is
/// lazy: only a mounted ChatDetailView that resolves `value` requests it.
@MainActor
final class ConversationRecommendedFollowup {
  /// The workspace session's Store, which keeps the selected key.
  let store: CCState.Store
  private let selectedKey = CCState.State<String?>(nil)
  private let lifetime = CCState.State(true)
  private let selectKey: Command<Void, String?>
  private let retire: Command<Void, Void>

  private let sync: ChatSync
  private let threadID: String
  private let didRequireUpgrade: @MainActor (Error) -> Void
  /// Whether the account allows sharing with AI services; the server writes the follow-up with one.
  private let sharesContent: @MainActor () async -> Bool
  private let lifecycleTasks: LifecycleTasks
  private var current: Task<ChatRecommendedFollowupSource?, Error>?
  private var closed = false

  init(
    sync: ChatSync, threadID: String, graph: CCState.Store,
    didRequireUpgrade: @escaping @MainActor (Error) -> Void,
    sharesContent: @escaping @MainActor () async -> Bool,
    lifecycleTasks: LifecycleTasks? = nil
  ) {
    store = graph
    self.sync = sync
    self.threadID = threadID
    self.didRequireUpgrade = didRequireUpgrade
    self.sharesContent = sharesContent
    self.lifecycleTasks = lifecycleTasks ?? LifecycleTasks()
    let selectedKey = selectedKey
    let lifetime = lifetime
    selectKey = Command { context, key in try context.set(selectedKey, key) }
    retire = Command { context in try context.set(lifetime, false) }
  }

  /// The follow-up for the selected key. A consumer shows it through `source(_:for:)`.
  lazy var value = makeValue()

  private func makeValue() -> Computed<Task<ChatRecommendedFollowupSource?, Error>> {
    Computed { [weak self] get, options in
      guard let self, try get(lifetime) else { throw CancellationError() }
      let key = try get(selectedKey)
      let signal = options.signal
      let task = Task.immediate { @MainActor [sync, threadID, didRequireUpgrade, sharesContent] in
        try Task.checkCancellation()
        try signal.checkCancellation()
        guard let key else { return nil as ChatRecommendedFollowupSource? }
        // Until the account allows sharing with AI services, the turn has no follow-up; a later
        // completed input asks again.
        guard await sharesContent() else { return nil }
        try Task.checkCancellation()
        try signal.checkCancellation()
        let followup: ChatRecommendedFollowup?
        do {
          followup = try await sync.recommendedFollowup(threadID: threadID, userEventID: key)
        } catch let error as APIClientError where error.statusCode == 426 {
          // Other failures only leave the turn without a follow-up; an upgrade blocks the
          // workspace. The original read keeps its failure.
          if !Task.isCancelled, !signal.isCancelled { didRequireUpgrade(error) }
          throw error
        }
        try Task.checkCancellation()
        try signal.checkCancellation()
        return followup.map { ChatRecommendedFollowupSource(eventID: key, followups: [$0]) }
      }
      lifecycleTasks.track(task)
      current = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  /// A resolved follow-up belongs only to the key it was requested for. An older key's value is
  /// never shown for a newer completed input, nor after a new message is sent.
  static func source(_ value: ChatRecommendedFollowupSource?, for key: String?)
    -> ChatRecommendedFollowupSource?
  {
    guard let value, let key, value.eventID == key else { return nil }
    return value
  }

  /// Selects the completed user input whose follow-up `value` requests.
  func demand(_ key: String?) {
    guard !closed else { return }
    do {
      guard try store.get(selectedKey) != key else { return }
      try store.set(selectKey, key)
    } catch { preconditionFailure("Cannot select the local follow-up key: \(error)") }
  }

  func close() {
    current?.cancel()
    current = nil
    guard !closed else { return }
    closed = true
    do { try store.set(retire) } catch {
      preconditionFailure("Cannot retire the local follow-up resource: \(error)")
    }
  }

  isolated deinit {
    current?.cancel()
    do { try store.set(retire) } catch {
      preconditionFailure("Cannot retire the recommended follow-up: \(error)")
    }
  }
}

import CCState
import ChatData
import ChatDomain
import Foundation

/// One resident conversation owns this history read. Confirmed history, delivery
/// reconciliation and native projection remain in ConversationStore, not in this graph.
/// The graph's values live in the workspace session's Store.
@MainActor
final class ConversationReadResources {
  private let lifecycleTasks: LifecycleTasks
  private let store: CCState.Store
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let sync: ChatSync
  private let threadID: String
  private let sleep: @Sendable (Duration) async throws -> Void
  private let didFail: @MainActor (Error) -> Void
  private var historyTask: Task<ChatHistory, Error>?
  private var closed = false

  init(
    sync: ChatSync, threadID: String, graph: CCState.Store,
    sleep: @escaping @Sendable (Duration) async throws -> Void,
    didFail: @escaping @MainActor (Error) -> Void,
    lifecycleTasks: LifecycleTasks? = nil
  ) {
    self.lifecycleTasks = lifecycleTasks ?? LifecycleTasks()
    store = graph
    self.sync = sync
    self.threadID = threadID
    self.sleep = sleep
    self.didFail = didFail
    let revision = revision
    let lifetime = lifetime
    reload = Command { context in
      guard try context.get(lifetime) else { throw CancellationError() }
      try context.set(revision, update: { $0 + 1 })
    }
  }

  private lazy var history = makeHistory()

  private func makeHistory() -> Computed<Task<ChatHistory, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(lifetime) else { throw CancellationError() }
      _ = try get(revision)
      let signal = options.signal
      let task = Task<ChatHistory, Error> { @MainActor [sync, threadID, sleep] in
        let value = try await ChatReadRecovery.read("chat history", sleep: sleep) {
          try await sync.eventHistory(threadID: threadID)
        }
        try Task.checkCancellation()
        try signal.checkCancellation()
        return value
      }
      lifecycleTasks.track(task)
      historyTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  /// Semantic refresh/realtime/foreground entry points request a new cycle. Merely
  /// hiding a detail or cancelling a UI waiter does not invalidate resident reads.
  /// The caller cancels only this cycle's original Task, never a replacement cycle's request.
  func refresh() throws -> Task<ChatHistory, Error> {
    try Task.checkCancellation()
    guard !closed else { throw CancellationError() }
    pause()
    try store.set(reload)
    do {
      return try store.get(history)
    } catch {
      pause()
      throw error
    }
  }

  /// A missing history subresource does not prove the chat is gone; only its parent read can.
  func confirmThreadAvailable() async throws {
    try await ChatReadRecovery.read("chat availability", sleep: sleep) {
      try await sync.confirmThreadAvailable(threadID: threadID)
    }
  }

  /// Background pause retires I/O; a later explicit refresh creates a fresh Task.
  func pause() {
    historyTask?.cancel()
    historyTask = nil
  }

  func close() {
    guard !closed else { return }
    closed = true
    pause()
    do { try store.set(lifetime, false) } catch { didFail(error) }
  }

  isolated deinit {
    historyTask?.cancel()
  }
}

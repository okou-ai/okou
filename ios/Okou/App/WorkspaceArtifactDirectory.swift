import CCState
import ChatData
import Foundation

/// One directory for workspace search and every composer. Only a confirmed disabled
/// switch selects the remote catalog. A cold read waits for sync, even on failure.
@MainActor
final class WorkspaceArtifactDirectory: Equatable {
  nonisolated static func == (lhs: WorkspaceArtifactDirectory, rhs: WorkspaceArtifactDirectory)
    -> Bool
  {
    lhs === rhs
  }

  private let store: CCState.Store
  private let sync: ChatSync
  private let features: WorkspaceFeatureSwitches
  private let featureSwitches: Computed<Task<SidebarFeatureSwitches, Error>>
  private let lifecycleTasks: LifecycleTasks
  private let revision = CCState.State(0)
  private let local = CCState.State<ArtifactIndex?>(nil)
  private var task: Task<ArtifactIndex?, Error>?
  private var closed = false

  init(
    store: CCState.Store, sync: ChatSync, features: WorkspaceFeatureSwitches,
    featureSwitches: Computed<Task<SidebarFeatureSwitches, Error>>, lifecycleTasks: LifecycleTasks
  ) {
    self.store = store
    self.sync = sync
    self.features = features
    self.featureSwitches = featureSwitches
    self.lifecycleTasks = lifecycleTasks
  }

  /// The feature read and checkpoint publication can both rerender the UI.
  /// Neither should restart a sync or let a pending switch select the remote catalog.
  lazy var value: Computed<Task<ArtifactIndex?, Error>> = computedTask { [weak self] get, options in
    guard let self, !closed else { throw CancellationError() }
    let signal = options.signal
    let switches: SidebarFeatureSwitches
    if let current = try get(features.confirmedValue).switches {
      switches = current
    } else {
      let loading = try get(featureSwitches)
      switches = try await features.available(whileRefreshing: loading)
      try signal.checkCancellation()
    }
    guard switches.isEnabled("artifactLocalSync") else { return nil }
    let pending = try get(fetch)
    if let saved = try get(local) { return saved }
    let index = try await pending.value
    try signal.checkCancellation()
    return index
  }

  private lazy var fetch = Computed<Task<ArtifactIndex?, Error>> { [weak self] get, options in
    guard let self, !closed else { throw CancellationError() }
    _ = try get(revision)
    let signal = options.signal
    let task = Task<ArtifactIndex?, Error> { @MainActor [weak self] in
      guard let self else { throw CancellationError() }
      try Task.checkCancellation()
      return try await load()
    }
    self.task = task
    lifecycleTasks.track(task)
    signal.onCancel { task.cancel() }
    return task
  }

  private func load() async throws -> ArtifactIndex {
    if try store.get(local) == nil, let cached = try await sync.cachedArtifactDirectory() {
      try Task.checkCancellation()
      try store.set(local, cached)
    }
    try Task.checkCancellation()
    let updated: ArtifactIndex?
    do {
      updated = try await sync.refreshArtifactDirectory()
    } catch let error as URLError where error.code != .cancelled {
      try Task.checkCancellation()
      guard let cached = try store.get(local) else { throw error }
      return cached
    }
    try Task.checkCancellation()
    if let updated { try store.set(local, updated) }
    guard let directory = try store.get(local) else { throw URLError(.badServerResponse) }
    return directory
  }

  func refresh() {
    guard !closed else { return }
    do { try store.set(revision, update: { $0 + 1 }) } catch {
      preconditionFailure("Cannot invalidate the artifact directory: \(error)")
    }
  }

  func close() {
    closed = true
    task?.cancel()
    task = nil
  }
}

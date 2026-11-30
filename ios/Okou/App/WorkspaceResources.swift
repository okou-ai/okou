import CCState
import ChatData
import Foundation
import OSLog

/// One graph per authenticated workspace; each endpoint has its own cached Task.
@MainActor
final class WorkspaceResources {
  let store = CCState.Store()
  private let lifetime = CCState.State(true)
  private struct RunModelReads {
    let available: WorkspaceRead<AvailableRunModels>
    let catalog: WorkspaceRead<ModelCatalog>
  }

  private let invalidateReads: Command<Void, Set<ChatInvalidation>>
  private let modelBootstrap: WorkspaceReadBootstrap?
  private let projectBootstrap: WorkspaceReadBootstrap?
  let projectList: Computed<Task<[ChatProject], Error>>
  let reloadProjects: Command<Void, Void>
  let sidebarDraftThreadIDs: Computed<Task<Set<String>, Error>>
  let reloadSidebarDrafts: Command<Void, Void>
  private let preference: WorkspaceRead<ModelPreference>
  private let available: WorkspaceRead<AvailableRunModels>
  private let catalog: WorkspaceRead<ModelCatalog>
  let featureSnapshot: WorkspaceFeatureSwitches
  let remoteDevices: RemoteDeviceResources
  private let features: WorkspaceRead<SidebarFeatureSwitches>
  private let projects: WorkspaceRead<[ChatProject]>
  private let sidebarDrafts: WorkspaceRead<Set<String>>
  private let feedSummary: WorkspaceRead<Bool>
  private let feedItems: WorkspaceRead<[ForYouCard]>
  var forYouSummary: Computed<Task<Bool, Error>> { feedSummary.value }
  var featureSwitches: Computed<Task<SidebarFeatureSwitches, Error>> { features.value }
  let configuration: Computed<Task<ChatModelConfiguration, Error>>

  init(
    client: APIClient, sync: ChatSync, sleep: @escaping @Sendable (Duration) async throws -> Void,
    modelBootstrap: WorkspaceReadBootstrap? = nil,
    projectBootstrap: WorkspaceReadBootstrap? = nil,
    lifecycleTasks: LifecycleTasks? = nil
  ) {
    self.modelBootstrap = modelBootstrap
    self.projectBootstrap = projectBootstrap
    let lifecycleTasks = lifecycleTasks ?? LifecycleTasks()
    let lifetime = lifetime
    let modelReadiness: (@MainActor () async throws -> Void)?
    if let modelBootstrap {
      modelReadiness = { try await modelBootstrap.wait() }
    } else {
      modelReadiness = nil
    }
    let service = ChatModelService(client: client)
    let preference = WorkspaceRead(
      "model preference", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      readiness: modelReadiness, read: service.preference)
    let available = WorkspaceRead(
      "available models", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      readiness: modelReadiness, read: service.availableModels)
    let catalog = WorkspaceRead(
      "model catalog", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      readiness: modelReadiness, read: service.catalog)
    let featureSnapshot = WorkspaceFeatureSwitches(
      sync: sync, service: service, store: store, lifecycleTasks: lifecycleTasks)
    self.featureSnapshot = featureSnapshot
    remoteDevices = RemoteDeviceResources(
      client: client, graph: store, switches: featureSnapshot.confirmedValue,
      lifetime: lifetime, lifecycleTasks: lifecycleTasks, sleep: sleep)
    let features = WorkspaceRead(
      "model feature switches", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      readiness: modelReadiness, read: featureSnapshot.refresh)
    self.preference = preference
    self.available = available
    self.catalog = catalog
    self.features = features
    let feed = ForYouFeed(client: client)
    feedSummary = WorkspaceRead(
      "For you summary", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: feed.hasUnread)
    feedItems = WorkspaceRead(
      "For you items", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: feed.cards)
    let featureValue = features.value
    let projectReadiness: (@MainActor () async throws -> Void)?
    if let projectBootstrap {
      projectReadiness = {
        try await projectBootstrap.wait()
        projectBootstrap.didScheduleRead()
      }
    } else {
      projectReadiness = nil
    }
    let projects = WorkspaceRead(
      "Projects", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      readiness: projectReadiness,
      read: sync.projectList)
    self.projects = projects
    projectList = projects.value
    reloadProjects = projects.reload
    let sidebarDrafts = WorkspaceRead(
      "sidebar drafts", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: ChatDraftRepository(client: client).threadIDs)
    self.sidebarDrafts = sidebarDrafts
    sidebarDraftThreadIDs = sidebarDrafts.value
    reloadSidebarDrafts = sidebarDrafts.reload
    let preferenceValue = preference.value
    let availableValue = available.value
    let catalogValue = catalog.value
    invalidateReads = Self.makeInvalidation(
      lifetime: lifetime, modelBootstrap: modelBootstrap, preference: preference,
      runModels: RunModelReads(available: available, catalog: catalog), features: features)
    configuration = computedTask { get, options in
      guard try get(lifetime) else { throw CancellationError() }
      // Collect every dependency and start independent I/O before awaiting any result.
      let preference = try get(preferenceValue)
      let available = try get(availableValue)
      let catalog = try get(catalogValue)
      let features = try get(featureValue)
      let value = try await ChatModelConfiguration(
        preference: preference.value, available: available.value, catalog: catalog.value,
        switches: featureSnapshot.available(whileRefreshing: features).effectiveSwitches)
      try Task.checkCancellation()
      try options.signal.checkCancellation()
      return value
    }
  }

  private static func makeInvalidation(
    lifetime: CCState.State<Bool>, modelBootstrap: WorkspaceReadBootstrap?,
    preference: WorkspaceRead<ModelPreference>, runModels: RunModelReads,
    features: WorkspaceRead<SidebarFeatureSwitches>
  ) -> Command<Void, Set<ChatInvalidation>> {
    Command { context, changes in
      guard try context.get(lifetime) else { throw CancellationError() }
      var full = changes.contains(.reconnected)
      if changes.contains(.startup) {
        full = (modelBootstrap?.beginStartup() ?? true) || full
      }
      if changes.contains(.initialSubscriptions) {
        full = (modelBootstrap?.subscriptionsReady() ?? true) || full
      }
      if changes.contains(where: \.coordinatesModelRecovery) {
        full = (modelBootstrap?.needsRecoveryRead ?? true) || full
      }
      if full { modelBootstrap?.didScheduleRead() }
      if full || changes.contains(.modelPreference) {
        try context.set(preference.reload)
      }
      if full || changes.contains(.runModels) {
        try context.set(runModels.available.reload)
        try context.set(runModels.catalog.reload)
      }
      if full { try context.set(features.reload) }
    }
  }

  func load() throws -> Task<ChatModelConfiguration, Error> {
    try preference.retryFailed(in: store)
    try available.retryFailed(in: store)
    try catalog.retryFailed(in: store)
    try features.retryFailed(in: store)
    return try store.get(configuration)
  }
  func availableFeatureSwitches() async throws -> SidebarFeatureSwitches {
    try features.retryFailed(in: store)
    return try await featureSnapshot.available(whileRefreshing: store.get(features.value))
  }

  /// The shared model catalog read, for views that resolve model names.
  var catalogValue: Computed<Task<ModelCatalog, Error>> { catalog.value }

  func loadCatalog() throws -> Task<ModelCatalog, Error> {
    try catalog.retryFailed(in: store)
    return try store.get(catalog.value)
  }

  func loadForYou() async throws -> [ForYouCard] {
    try store.set(feedItems.reload)
    return try await store.get(feedItems.value).value
  }

  func refreshForYouSummary() throws {
    try store.set(feedSummary.reload)
  }

  func invalidate(_ changes: Set<ChatInvalidation>) throws {
    try store.set(invalidateReads, changes)
  }

  func retrySidebarDrafts() throws {
    try sidebarDrafts.retryFailed(in: store)
  }

  func retryProjects() throws {
    try projects.retryFailed(in: store)
  }

  func prepareSettings() throws {
    try features.retryFailed(in: store)
  }

  func close() {
    modelBootstrap?.close()
    projectBootstrap?.close()
    feedSummary.close()
    feedItems.close()
    preference.close()
    available.close()
    catalog.close()
    features.close()
    remoteDevices.close()
    featureSnapshot.close()
    projects.close()
    sidebarDrafts.close()
    do { try store.set(lifetime, false) } catch {
      Logger(subsystem: "ai.okou.ios", category: "WorkspaceResources")
        .error(
          "event=workspace.resources.retired_observers.notify.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
        )
    }
  }
}

@MainActor
final class RemoteDeviceResources {
  enum Mutation: Sendable {
    case create(UUID, String)
    case move(ChatRemoteDevice.Connection, UUID)
    case policy(ChatRemoteDevices.Policy, UUID)
  }

  struct WriteState: Equatable {
    var saving = false
    var error: String?
  }

  let enabled: Computed<Bool>
  let directory: Computed<Task<[ChatRemoteDevice], Error>>
  let writeState: Computed<WriteState>
  private let write = CCState.State(WriteState())
  private let service: ChatRemoteDevices
  private let read: WorkspaceRead<[ChatRemoteDevice]>
  private let graph: CCState.Store
  private let lifecycleTasks: LifecycleTasks
  private var closed = false

  init(
    client: APIClient, graph: CCState.Store, switches: Computed<WorkspaceFeatureSwitches.Confirmed>,
    lifetime: CCState.State<Bool>, lifecycleTasks: LifecycleTasks,
    sleep: @escaping @Sendable (Duration) async throws -> Void
  ) {
    self.graph = graph
    self.lifecycleTasks = lifecycleTasks
    let service = ChatRemoteDevices(client: client)
    self.service = service
    let read = WorkspaceRead(
      "remote devices", sleep: sleep, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: service.list)
    self.read = read
    directory = read.value
    enabled = Computed { get in try get(switches).switches?.usesRemoteDevices == true }
    let write = write
    writeState = Computed { try $0(write) }
  }

  func refresh() {
    try? graph.set(read.reload)
  }

  func reload() async {
    refresh()
    _ = try? await graph.get(directory).value
  }

  func apply(_ mutation: Mutation) async -> Bool {
    guard !closed, (try? graph.get(write).saving) != true else { return false }
    try? graph.set(write, WriteState(saving: true))
    let task = Task { @MainActor [service] in
      switch mutation {
      case .create(let id, let name): try await service.create(id: id, displayName: name)
      case .move(let connection, let id): try await service.move(connection, to: id)
      case .policy(let policy, let id): try await service.setPolicy(policy, deviceID: id)
      }
    }
    lifecycleTasks.track(task)
    do {
      try await task.value
      guard !closed else { return false }
      try graph.set(read.reload)
      try graph.set(write, WriteState())
      return true
    } catch {
      if !closed {
        try? graph.set(
          write, WriteState(error: String(localized: "Could not save the device change.")))
      }
      return false
    }
  }

  func approve(_ action: ChatRemoteDeviceApprovalAction) async throws {
    guard !closed else { throw CancellationError() }
    try await service.approve(deviceID: action.deviceID, threadID: action.threadID)
    try Task.checkCancellation()
    refresh()
  }

  func close() {
    closed = true
    read.close()
  }
}

/// The graph owns caching; this small endpoint owner adds retry and cancellation.
@MainActor
private final class WorkspaceRead<Value: Sendable> {
  private let lifecycleTasks: LifecycleTasks
  private let revision = CCState.State(0)
  private let lifetime: CCState.State<Bool>
  private let readiness: (@MainActor () async throws -> Void)?
  private let operation: String
  private let sleep: @Sendable (Duration) async throws -> Void
  private let read: @MainActor () async throws -> Value
  private var task: Task<Value, Error>?
  private var closed = false
  private var failed = false

  init(
    _ operation: String, sleep: @escaping @Sendable (Duration) async throws -> Void,
    lifetime: CCState.State<Bool>, lifecycleTasks: LifecycleTasks,
    readiness: (@MainActor () async throws -> Void)? = nil,
    read: @escaping @MainActor () async throws -> Value
  ) {
    self.operation = operation
    self.lifecycleTasks = lifecycleTasks
    self.lifetime = lifetime
    self.readiness = readiness
    self.sleep = sleep
    self.read = read
  }

  lazy var value = Computed<Task<Value, Error>> { [weak self] get, options in
    guard let self, try get(lifetime), !closed else { throw CancellationError() }
    _ = try get(revision)
    let readiness = readiness
    failed = false
    let signal = options.signal
    let task = Task.immediate { @MainActor [weak self, operation, sleep, read, readiness] in
      do {
        try await readiness?()
        try Task.checkCancellation()
        try signal.checkCancellation()
        let value = try await ChatReadRecovery.read(operation, sleep: sleep, body: read)
        try Task.checkCancellation()
        try signal.checkCancellation()
        guard self?.closed == false else { throw CancellationError() }
        return value
      } catch {
        if !Task.isCancelled, !signal.isCancelled { self?.failed = true }
        throw error
      }
    }
    lifecycleTasks.track(task)
    self.task = task
    signal.onCancel { task.cancel() }
    return task
  }

  lazy var reload = Command<Void, Void> { [weak self] context in
    guard let self, try context.get(lifetime), !closed else { throw CancellationError() }
    task?.cancel()
    try context.set(revision, update: { $0 + 1 })
  }

  func retryFailed(in store: CCState.Store) throws {
    guard !closed else { throw CancellationError() }
    if failed { try store.set(reload) }
  }

  func close() {
    closed = true
    task?.cancel()
    task = nil
  }

  isolated deinit { task?.cancel() }
}

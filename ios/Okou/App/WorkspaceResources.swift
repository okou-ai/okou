import CCState
import ChatData
import Foundation
import OSLog

/// One graph per authenticated workspace; each endpoint has its own cached Task.
@MainActor
final class WorkspaceResources {
  var didRequireUpgrade: (@MainActor (Error) -> Void)? {
    didSet {
      userModels.didRequireUpgrade = didRequireUpgrade
      features.didRequireUpgrade = didRequireUpgrade
      projects.didRequireUpgrade = didRequireUpgrade
      feedSummary.didRequireUpgrade = didRequireUpgrade
      feedItems.didRequireUpgrade = didRequireUpgrade
      remoteDevices.didRequireUpgrade = didRequireUpgrade
    }
  }
  let store = CCState.Store()
  private let lifetime = CCState.State(true)
  private let connection = CCState.State(RealtimeConnectionStatus.connecting)
  var connectionStatus: RealtimeConnectionStatus {
    do { return try store.get(connection) } catch {
      preconditionFailure("Cannot read workspace connection: \(error)")
    }
  }

  func recordConnection(_ status: RealtimeConnectionStatus) {
    do {
      guard try store.get(lifetime) else { return }
      try store.set(connection, status)
    } catch {
      preconditionFailure("Cannot update workspace connection: \(error)")
    }
  }

  private let invalidateReads: Command<Void, Set<ChatInvalidation>>
  let projectList: Computed<Task<[ChatProject], Error>>
  let reloadProjects: Command<Void, Void>
  private let userModels: WorkspaceRead<UserModelsResponse>
  let featureSnapshot: WorkspaceFeatureSwitches
  let connectorAccess: ChatComposerAccess
  let artifactDirectory: WorkspaceArtifactDirectory
  let remoteDevices: RemoteDeviceResources
  private let features: WorkspaceRead<SidebarFeatureSwitches>
  private let projects: WorkspaceRead<[ChatProject]>
  private let feedSummary: WorkspaceRead<Bool>
  private let feedItems: WorkspaceRead<[ForYouCard]>
  var forYouSummary: Computed<Task<Bool, Error>> { feedSummary.value }
  var featureSwitches: Computed<Task<SidebarFeatureSwitches, Error>> { features.value }
  let configuration: Computed<Task<ChatModelConfiguration, Error>>

  init(
    client: APIClient, sync: ChatSync,
    lifecycleTasks: LifecycleTasks? = nil
  ) {
    let lifecycleTasks = lifecycleTasks ?? LifecycleTasks()
    let lifetime = lifetime
    let service = ChatModelService(client: client)
    let userModels = WorkspaceRead(
      "user models", lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: service.userModels)
    let featureSnapshot = WorkspaceFeatureSwitches(
      sync: sync, service: service, store: store, lifecycleTasks: lifecycleTasks)
    self.featureSnapshot = featureSnapshot
    let features = WorkspaceRead(
      "model feature switches", lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: featureSnapshot.refresh)
    connectorAccess = ChatComposerAccess(client: client, sync: sync)
    remoteDevices = RemoteDeviceResources(
      client: client, graph: store, lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      savedDirectory: SavedComputerDirectory(sync: sync, graph: store))
    self.userModels = userModels
    self.features = features
    artifactDirectory = WorkspaceArtifactDirectory(
      store: store, sync: sync, lifecycleTasks: lifecycleTasks)
    let feed = ForYouFeed(client: client)
    feedSummary = WorkspaceRead(
      "For you summary", lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: feed.hasUnread)
    feedItems = WorkspaceRead(
      "For you items", lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: feed.cards)
    let featureValue = features.value
    let projects = WorkspaceRead(
      "Projects", lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: sync.projectList)
    self.projects = projects
    projectList = projects.value
    reloadProjects = projects.reload
    let userModelsValue = userModels.value
    invalidateReads = Self.makeInvalidation(
      lifetime: lifetime, userModels: userModels,
      features: features)
    configuration = computedTask { get, options in
      guard try get(lifetime) else { throw CancellationError() }
      // Collect every dependency and start independent I/O before awaiting any result.
      let userModels = try get(userModelsValue)
      let features = try get(featureValue)
      let value = try await ChatModelConfiguration(
        userModels: userModels.value,
        switches: featureSnapshot.available(whileRefreshing: features).effectiveSwitches)
      try Task.checkCancellation()
      try options.signal.checkCancellation()
      return value
    }
  }

  private static func makeInvalidation(
    lifetime: CCState.State<Bool>,
    userModels: WorkspaceRead<UserModelsResponse>,
    features: WorkspaceRead<SidebarFeatureSwitches>
  ) -> Command<Void, Set<ChatInvalidation>> {
    Command { context, changes in
      guard try context.get(lifetime) else { throw CancellationError() }
      let full = changes.contains(where: \.requiresFullRefresh)
      if full || changes.contains(.modelPreference) || changes.contains(.runModels) {
        try context.set(userModels.reload)
      }
      if full { try context.set(features.reload) }
    }
  }

  func load() throws -> Task<ChatModelConfiguration, Error> {
    try userModels.retryFailed(in: store)
    try features.retryFailed(in: store)
    return try store.get(configuration)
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

  func prepareSettings() throws {
    try features.retryFailed(in: store)
  }

  func close() {
    feedSummary.close()
    feedItems.close()
    userModels.close()
    artifactDirectory.close()
    features.close()
    remoteDevices.close()
    featureSnapshot.close()
    projects.close()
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
    case control(ChatRemoteDevices.Policy?, UUID)
    case stopNetwork(UUID)
    case rename(UUID, String)
    case delete(UUID)
  }

  struct WriteState: Equatable {
    var saving = false
    var error: String?
  }

  var didRequireUpgrade: (@MainActor (Error) -> Void)? {
    didSet { read.didRequireUpgrade = didRequireUpgrade }
  }
  let savedComputers: Computed<[SavedComputer]>
  let viewer = ComputerViewer()
  private(set) lazy var computers = makeComputers()
  private let accesses = CCState.State([UUID: Int]())
  private var accessAtReadStart = 0
  let recentAccess: Computed<[UUID: Int]>
  private var checks = LifecycleTasks()
  let directory: Computed<Task<[ChatRemoteDevice], Error>>
  let writeState: Computed<WriteState>
  private let write = CCState.State(WriteState())
  private let service: ChatRemoteDevices
  private let read: WorkspaceRead<[ChatRemoteDevice]>
  private let graph: CCState.Store
  private let lifecycleTasks: LifecycleTasks
  private var closed = false

  init(
    client: APIClient, graph: CCState.Store,
    lifetime: CCState.State<Bool>, lifecycleTasks: LifecycleTasks,
    savedDirectory: SavedComputerDirectory? = nil
  ) {
    savedComputers = Computed { get in
      guard let savedDirectory else { return [] }
      return try get(savedDirectory.value)
    }
    self.graph = graph
    self.lifecycleTasks = lifecycleTasks
    #if DEBUG || STAGING
      let client = ComputerPicturePreview.workspaceClient ?? client
    #endif
    let accesses = accesses
    recentAccess = Computed { try $0(accesses) }
    let service = ChatRemoteDevices(client: client)
    self.service = service
    let read = WorkspaceRead(
      "remote devices", lifetime: lifetime, lifecycleTasks: lifecycleTasks,
      read: {
        if let devices = try await savedDirectory?.list() { return devices }
        try Task.checkCancellation()
        return try await service.list()
      })
    self.read = read
    let directory = read.value
    self.directory = directory
    let write = write
    writeState = Computed { try $0(write) }
  }

  private func makeComputers() -> Computed<Task<ComputerDirectoryRead, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed else { throw CancellationError() }
      let devices = try get(directory)
      let signal = options.signal
      let task = Task { @MainActor [checks, service, accessAtReadStart] in
        let value = try await devices.value
        try Task.checkCancellation()
        try signal.checkCancellation()
        return ComputerDirectoryRead(
          devices: value, service: service, tasks: checks, accessAtReadStart: accessAtReadStart)
      }
      signal.onCancel { task.cancel() }
      lifecycleTasks.track(task)
      return task
    }
  }

  func refresh() {
    try? reloadDirectory()
  }

  private func reloadDirectory() throws {
    guard !closed else { throw CancellationError() }
    lifecycleTasks.track(checks.close())
    checks = LifecycleTasks()
    accessAtReadStart = try graph.get(accesses).values.max() ?? 0
    try graph.set(read.reload)
  }

  func reload() async {
    refresh()
    _ = try? await graph.get(directory).value
  }

  func checkComputers() async throws -> ChatComputerDirectory {
    try reloadDirectory()
    let devices = try await graph.get(directory).value
    try Task.checkCancellation()
    return ChatComputerDirectory(devices: devices)
  }

  func retry(_ entry: ComputerRead) {
    guard !closed else { return }
    try? graph.set(entry.retry)
  }

  /// The row can be retained during a refresh. Resolve the device and
  /// the requested capability against the current directory before using it.
  func readyComputer(id: UUID, mode: ChatComputer.Mode?) async throws
    -> ChatComputer
  {
    guard !closed else { throw CancellationError() }
    let source = try graph.get(computers)
    let list = try await source.value
    try Task.checkCancellation()
    guard !closed, try graph.get(computers) == source,
      let entry = list.entry(id), entry.computer.connection?.id == id,
      mode.map(entry.computer.supports) ?? entry.computer.supportsResources
    else { throw CancellationError() }
    let check = try graph.get(entry.value)
    entry.prioritize()
    let result = try await check.value
    try Task.checkCancellation()
    guard !closed, try graph.get(computers) == source, try graph.get(entry.value) == check,
      result.reachable, result.connection?.id == id,
      mode.map(result.supports) ?? result.supportsResources
    else { throw CancellationError() }
    return result
  }

  func folders(on deviceID: UUID, path: String?) async throws -> ComputerFolderListing {
    guard !closed else { throw CancellationError() }
    let source = try graph.get(computers)
    let list = try await source.value
    try Task.checkCancellation()
    guard !closed, try graph.get(computers) == source else { throw CancellationError() }
    guard
      list.directory.computers.contains(where: {
        !$0.isAndroid && $0.connection?.id == deviceID
      })
    else { throw FolderReadError.access }
    let result = try await ComputerFileSearch.folders(
      on: deviceID, path: path, devices: service)
    try Task.checkCancellation()
    guard !closed, try graph.get(computers) == source else { throw CancellationError() }
    return result
  }

  func resourceOffer(id: UUID) async throws -> ComputerOffer {
    let computer = try await readyComputer(id: id, mode: nil)
    try Task.checkCancellation()
    let data = try await service.openResources(computer)
    try Task.checkCancellation()
    guard !closed else { throw CancellationError() }
    return try ComputerOffer.parse(data, host: id)
  }

  enum Authorization: Sendable {
    case connect
    case stream(sessionID: UUID)
  }

  func authorize(_ session: ChatComputer.Session, request: Authorization) async throws -> Data {
    _ = try await readyComputer(
      id: session.deviceID, mode: session.mode)
    try Task.checkCancellation()
    switch request {
    case .connect: return try await service.open(session)
    case .stream(let sessionID):
      let grant = try await service.authorizeStream(session, sessionID: sessionID)
      try Task.checkCancellation()
      guard !closed else { throw CancellationError() }
      // Reorder the existing rows without invalidating their live host checks.
      try graph.set(
        accesses,
        update: { current in
          var next = current
          next[session.deviceID] = (current.values.max() ?? 0) + 1
          return next
        })
      return grant
    }
  }

  func apply(_ mutation: Mutation) async -> Bool {
    guard !closed, (try? graph.get(write).saving) != true else { return false }
    try? graph.set(write, WriteState(saving: true))
    let task = Task { @MainActor [service] in
      switch mutation {
      case .control(let policy, let id): try await service.setControl(policy, deviceID: id)
      case .stopNetwork(let id): try await service.stopNetworkAccess(deviceID: id)
      case .rename(let id, let name): try await service.rename(deviceID: id, displayName: name)
      case .delete(let id): try await service.delete(deviceID: id)
      }
    }
    lifecycleTasks.track(task)
    do {
      try await task.value
      guard !closed else { return false }
      if case .delete(let id) = mutation, viewer.current?.selection.id == id {
        viewer.close()
      }
      try reloadDirectory()
      try graph.set(write, WriteState())
      return true
    } catch {
      if !closed {
        let message: String
        if case .delete = mutation {
          message = ChatRequestFailure.message(for: error)
        } else {
          message = String(localized: "Could not save the device change.")
        }
        try? graph.set(write, WriteState(error: message))
      }
      return false
    }
  }

  func close() {
    closed = true
    viewer.close()
    lifecycleTasks.track(checks.close())
    read.close()
  }
}

/// The graph owns caching; this small endpoint owner adds retry and cancellation.
@MainActor
private final class WorkspaceRead<Value: Sendable> {
  private let lifecycleTasks: LifecycleTasks
  private let revision = CCState.State(0)
  private let lifetime: CCState.State<Bool>
  private let operation: String
  private let read: @MainActor () async throws -> Value
  var didRequireUpgrade: (@MainActor (Error) -> Void)?
  private var task: Task<Value, Error>?
  private var closed = false
  private var failed = false

  init(
    _ operation: String,
    lifetime: CCState.State<Bool>, lifecycleTasks: LifecycleTasks,
    read: @escaping @MainActor () async throws -> Value
  ) {
    self.operation = operation
    self.lifecycleTasks = lifecycleTasks
    self.lifetime = lifetime
    self.read = read
  }

  lazy var value = Computed<Task<Value, Error>> { [weak self] get, options in
    guard let self, try get(lifetime), !closed else { throw CancellationError() }
    _ = try get(revision)
    failed = false
    let signal = options.signal
    let task = Task.immediate { @MainActor [weak self, operation, read] in
      do {
        try Task.checkCancellation()
        try signal.checkCancellation()
        let value = try await ChatRead.perform(operation, body: read)
        try Task.checkCancellation()
        try signal.checkCancellation()
        guard self?.closed == false else { throw CancellationError() }
        return value
      } catch {
        if !Task.isCancelled, !signal.isCancelled {
          self?.failed = true
          if self?.closed == false, (error as? APIClientError)?.statusCode == 426 {
            self?.didRequireUpgrade?(error)
          }
        }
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

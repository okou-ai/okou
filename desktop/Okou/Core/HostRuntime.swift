import CoreServices
import Foundation

private final class SkillDirectoryWatcher: @unchecked Sendable {
  private let lock = NSLock()
  private let queue = DispatchQueue(label: "ai.okou.desktop.skill-watch")
  private var stream: FSEventStreamRef?
  private let onChange: @Sendable () -> Void

  init(paths: [String], onChange: @escaping @Sendable () -> Void) {
    self.onChange = onChange
    guard !paths.isEmpty else { return }
    var context = FSEventStreamContext(
      version: 0,
      info: Unmanaged.passUnretained(self).toOpaque(),
      retain: nil,
      release: nil,
      copyDescription: nil
    )
    let callback: FSEventStreamCallback = { _, info, _, _, _, _ in
      guard let info else { return }
      let watcher = Unmanaged<SkillDirectoryWatcher>.fromOpaque(info).takeUnretainedValue()
      watcher.onChange()
    }
    let flags = FSEventStreamCreateFlags(
      kFSEventStreamCreateFlagUseCFTypes | kFSEventStreamCreateFlagNoDefer
    )
    if let stream = FSEventStreamCreate(
      kCFAllocatorDefault,
      callback,
      &context,
      paths as CFArray,
      FSEventStreamEventId(kFSEventStreamEventIdSinceNow),
      0.5,
      flags
    ) {
      FSEventStreamSetDispatchQueue(stream, queue)
      FSEventStreamStart(stream)
      self.stream = stream
    }
  }

  func stop() {
    lock.lock()
    let activeStream = stream
    stream = nil
    lock.unlock()
    guard let activeStream else { return }
    FSEventStreamStop(activeStream)
    FSEventStreamInvalidate(activeStream)
    FSEventStreamRelease(activeStream)
  }

  deinit {
    stop()
  }
}

public enum HostAuthorityFailure: Sendable {
  case authentication, permissionDenied, connectionInvalid, computerLimitReached
}

public struct RuntimeState: Sendable {
  public var status = "offline"
  public var hostId: String?
  public var lastError: String?
  public var authorityFailure: HostAuthorityFailure?
  public var updateRequired = false
  public var minimumSupportedVersion: String?
  public var recoveryAttempt = 0
  public var retryAt: Date?
  public var errors: [String] = []
  public var accessState: RemoteDeviceAccessState?
  public init() {}
  public var busy: Bool { false }
}

public actor HostRuntime {
  private let api: APIClient
  private let executor: CommandExecutor
  private let enableWorkspaceIndexing: Bool
  private let enableRemoteAccessSync: Bool
  private let requestUpdate: (@MainActor @Sendable () -> Void)?
  private let skillScanner = WorkspaceSkillScanner()
  private let installationId: String
  private let hostName: String
  private let version: String
  private let tokenProvider: @Sendable (Bool) async throws -> String
  private let onChange: @MainActor @Sendable (RuntimeState) -> Void
  private var generation = 0
  private var running = false
  private var acceptingCommands = false
  private struct Connection: Sendable {
    let hostId: String
    let generation: Int
    let rendezvous: Bool
    init?(registration: ComputerUseHostRegistration) {
      guard registration.rendezvous || registration.v3Channel != nil,
        UUID(uuidString: registration.hostId) != nil, registration.connectionGeneration > 0
      else { return nil }
      hostId = registration.hostId
      generation = registration.connectionGeneration
      rendezvous = registration.rendezvous
    }
    func body(_ value: JSONValue) -> JSONValue {
      guard case .object(var fields) = value else { return value }
      fields["connectionGeneration"] = .number(Double(generation))
      return .object(fields)
    }
    var state: ApiRoute { ApiRoutes.computerUseHostState(hostId: hostId) }
    var stop: ApiRoute { ApiRoutes.computerUseHostStop(hostId: hostId) }
  }
  private var connection: Connection?
  private var stateTask: Task<Void, Never>?
  private var lastObservedState: JSONValue?
  private var pendingStateRefresh = false
  private var stateDiagnostics = HostRequestDiagnostics()
  private var notificationReady = false
  private var presenceTask: Task<Void, Never>?
  private var notificationTask: Task<Void, Never>?
  private var notificationStops = 0
  private var workspaceSyncTask: Task<Void, Never>?
  private var pendingWorkspaceSync = false
  private var accessSyncTask: Task<Bool, Never>?
  private var pendingAccessSync = false
  private var skillWatcher: SkillDirectoryWatcher?
  private var watchedSkillPaths: [String] = []
  private var presenceReady = false
  private var stopTask: Task<Void, Never>?
  private var registrationTask: (generation: Int, task: Task<Void, Error>)?
  private var state = RuntimeState()
  private var permissions: JSONValue = .object([
    "accessibility": .bool(false), "screenRecording": .bool(false),
  ])

  public init(
    api: APIClient, executor: CommandExecutor, installationId: String, hostName: String,
    version: String,
    enableWorkspaceIndexing: Bool = false,
    enableRemoteAccessSync: Bool = false,
    requestUpdate: (@MainActor @Sendable () -> Void)? = nil,
    tokenProvider: @escaping @Sendable (Bool) async throws -> String,
    onChange: @escaping @MainActor @Sendable (RuntimeState) -> Void
  ) {
    self.api = api
    self.executor = executor
    self.enableWorkspaceIndexing = enableWorkspaceIndexing
    self.enableRemoteAccessSync = enableRemoteAccessSync
    self.requestUpdate = requestUpdate
    self.installationId = installationId
    self.hostName = hostName
    self.version = version
    self.tokenProvider = tokenProvider
    self.onChange = onChange
  }
  public func updatePermissions(_ value: JSONValue) async {
    permissions = value
    await executor.node.updatePermissions(value)
    await refreshAdvertisement()
  }
  public func refreshAdvertisement() async {
    guard let connection, running, acceptingCommands else { return }
    let current = generation
    let observed = advertisedFingerprint(await body(refreshIrohProof: false))
    guard current == generation, observed != lastObservedState else { return }
    // The local permission check must not resubmit a failed state change.
    lastObservedState = observed
    requestStateRefresh(generation: current, connection: connection)
  }
  public func refreshIrohRelay() async {
    guard let connection, running, acceptingCommands else { return }
    requestStateRefresh(generation: generation, connection: connection)
  }
  private func advertisedFingerprint(_ payload: JSONValue) -> JSONValue {
    guard case .object(var fields) = payload else { return payload }
    if let transport = fields["irohTransport"],
      let structural = NodeProcessManager.irohTransportStructuralDescriptor(transport)
    {
      fields["irohTransport"] = structural
    }
    return .object(fields)
  }
  private func body(refreshIrohProof: Bool = true) async -> JSONValue {
    let irohTransport: JSONValue? =
      refreshIrohProof
      ? await executor.node.freshIrohTransport()
      : await executor.node.irohTransport
    var capabilities = await executor.supportedCapabilities(includeV2: connection?.rendezvous ?? true)
    if requestUpdate != nil { capabilities.append("node.update.v1") }
    if capabilities.contains(NodeProcessManager.nodeTunnelCapability) {
      capabilities.append("node.rendezvous.v1")
    }
    if capabilities.contains(NodeProcessManager.nodeTunnelV3Capability) {
      capabilities.append("node.v3.presence.v1")
    }
    var fields: [String: JSONValue] = [
      "installationId": .string(installationId), "hostName": .string(hostName),
      "appVersion": .string(version),
      "osVersion": .string(ProcessInfo.processInfo.operatingSystemVersionString),
      "supportedCapabilities": .strings(capabilities),
      "permissions": permissions,
    ]
    if let irohTransport {
      fields["irohTransport"] = irohTransport
    }
    return .object(fields)
  }
  private static func isInvalidIrohTransport(_ response: APIResponse) -> Bool {
    guard response.status == 403,
      let rejection = try? response.decode(ApiError.self)
    else { return false }
    return rejection.error.code == "INVALID_IROH_TRANSPORT"
  }
  private func parsedConnection(_ response: APIResponse) -> Connection? {
    (try? response.decode(ComputerUseHostRegistration.self)).flatMap(Connection.init(registration:))
  }
  private func request(
    _ route: ApiRoute, connection: Connection, body: JSONValue, timeout: TimeInterval,
    generation current: Int, trace: APIRequestTrace? = nil
  ) async throws -> APIResponse {
    let provider = tokenProvider
    return try await api.authenticatedRequest(
      route, body: connection.body(body), timeout: timeout, trace: trace,
      tokenProvider: { forceRefresh in
        let token = try await provider(forceRefresh)
        try await self.checkGeneration(current)
        return token
      })
  }
  private func checkGeneration(_ current: Int) throws {
    guard running, generation == current else { throw CancellationError() }
  }
  private func publish() async { await onChange(state) }
  public func start() async {
    guard !running, stopTask == nil, notificationStops == 0 else { return }
    generation += 1
    state.authorityFailure = nil
    let current = generation
    running = true
    acceptingCommands = true
    state.status = "connecting"
    state.lastError = nil
    state.updateRequired = false
    state.minimumSupportedVersion = nil
    await executor.node.setReadinessObserver { [weak self] in
      await self?.refreshAdvertisement()
    }
    await executor.node.setRelayRefreshObserver { [weak self] in
      await self?.refreshIrohRelay()
    }
    await executor.node.setInstallationId(installationId)
    await executor.node.updatePermissions(permissions)
    await executor.node.start()
    await publish()
    guard running, current == generation else { return }
    let registering = Task { try await self.register(generation: current) }
    registrationTask = (current, registering)
    defer { if registrationTask?.generation == current { registrationTask = nil } }
    do {
      try await registering.value
    } catch is CancellationError { return } catch {
      guard running, current == generation, !(await rejectAuthentication(error)) else { return }
      running = false
      acceptingCommands = false
      await executor.node.stop()
      state.status = "error"
      state.lastError = error.localizedDescription
      await publish()
    }
  }
  private func register(generation current: Int) async throws {
    let advertised = await body()
    var registrationBody = advertised
    // Each host generation keeps the transport selected at registration.
    registrationBody["livenessMode"] = .string("presence")
    registrationBody["presenceOnly"] = .bool(true)
    registrationBody["rendezvous"] = .bool(await executor.node.supportsTunnelV2)
    try checkGeneration(current)
    let response = try await api.authenticatedRequest(
      ApiRoutes.computerUseHostRegister, body: registrationBody, timeout: 10,
      tokenProvider: tokenProvider)
    guard running, current == generation else {
      if let lateConnection = parsedConnection(response) {
        _ = try? await api.authenticatedRequest(
          lateConnection.stop, body: lateConnection.body(.object([:])),
          timeout: 5, tokenProvider: tokenProvider)
      }
      return
    }
    guard (200..<300).contains(response.status) else {
      if Self.isInvalidIrohTransport(response) {
        throw DesktopFailure(
          "invalid_iroh_transport",
          "Unable to verify Tunnel v3 proof during host registration (HTTP 403)")
      }
      if response.status == 426 { recordUpgradeRequirement(response) }
      if [401, 403, 404, 409, 426].contains(response.status) {
        running = false
        if response.status == 403, let rejection = try? response.decode(ApiError.self),
          rejection.error.code == "COMPUTER_LIMIT_REACHED"
        {
          state.status = "error"
          state.authorityFailure = .computerLimitReached
          state.lastError = rejection.error.message
          await publish()
          return
        }
        state.status = response.status == 403 ? "disabled" : "error"
        state.authorityFailure =
          response.status == 401
          ? .authentication
          : response.status == 403
            ? .permissionDenied : response.status == 409 ? .connectionInvalid : nil
        state.lastError =
          response.status == 409
          ? "Computer Use is already active in another Desktop session."
          : response.status == 404
            ? "Computer Use is temporarily unavailable until the service is updated."
            : response.status == 426
              ? "This version of Okou must be updated."
              : response.status == 401
                ? "Sign in and select a workspace before going online."
                : "Computer Use is disabled for this account."
        await publish()
        return
      }
      throw DesktopFailure(
        "network_error", "Unable to register Computer Use host (HTTP \(response.status))")
    }
    let registration = try response.decode(ComputerUseHostRegistration.self)
    guard let connection = Connection(registration: registration) else {
      throw DesktopFailure("invalid_response", "Host registration response is missing its identity")
    }
    self.connection = connection
    await executor.node.setHostId(connection.hostId)
    if let channel = registration.v3Channel {
      let requests = await executor.node.startPresence(channel)
      presenceTask = Task {
        for await message in requests {
          guard !Task.isCancelled, generation == current, acceptingCommands else { return }
          await handlePresenceRequest(message, generation: current, connection: connection)
        }
      }
    }
    if let relays = registration.irohRelays, !relays.isEmpty {
      await executor.node.setIrohRelays(relays, token: registration.irohRelayToken)
    }
    lastObservedState = advertisedFingerprint(advertised)
    state.hostId = connection.hostId
    notificationReady = false
    state.status = "connecting"
    state.lastError = nil
    state.recoveryAttempt = 0
    state.retryAt = nil
    await publish()
    guard running, acceptingCommands, generation == current else { return }
    await refreshAdvertisement()
    guard running, acceptingCommands, generation == current else { return }
    if registration.rendezvous {
      notificationTask = Task {
        await self.nodeLoop(generation: current, connection: connection)
      }
    }
    if presenceTask == nil {
      requestWorkspaceSync(generation: current, connection: connection)
      requestAccessSync(generation: current, connection: connection)
    }
  }
  public func waitForUpdateWindow() async -> Bool {
    await executor.node.waitForUpdateWindow()
  }

  public func stop() async {
    if let stopTask {
      await stopTask.value
      return
    }
    let draining = Task { await self.stopRuntime() }
    stopTask = draining
    await draining.value
    stopTask = nil
  }
  private func stopRuntime() async {
    acceptingCommands = false
    state.status = "stopping"
    // Stop the node first: GOAWAY refuses new streams, and the sessions it
    // drains close as `shutdown` rather than `access_revoked`, so clients see
    // a stopping host instead of a revoked device.
    await stopNotifications()
    await publish()
    if connection == nil {
      running = false
      generation += 1
    }
    // A delayed registration owns its late-connection cleanup. Wait for that
    // request before allowing application termination to discard its result.
    _ = try? await registrationTask?.task.value
    running = false
    generation += 1
    stateTask?.cancel()
    stateTask = nil
    workspaceSyncTask?.cancel()
    workspaceSyncTask = nil
    pendingWorkspaceSync = false
    accessSyncTask?.cancel()
    accessSyncTask = nil
    pendingAccessSync = false
    skillWatcher?.stop()
    skillWatcher = nil
    watchedSkillPaths = []
    lastObservedState = nil
    pendingStateRefresh = false
    stateDiagnostics.finish(outcome: .stopped)
    if let connection {
      do {
        let response = try await api.authenticatedRequest(
          connection.stop, body: connection.body(.object([:])), timeout: 5,
          tokenProvider: tokenProvider)
        if response.status != 401 && !(200..<300).contains(response.status) {
          throw DesktopFailure("network_error", "Unable to stop host (HTTP \(response.status))")
        }
      } catch { state.errors.append(error.localizedDescription) }
    }
    connection = nil
    state.status = "offline"
    state.hostId = nil
    state.accessState = nil
    state.retryAt = nil
    await executor.stop()
    await publish()
  }
  private func publishConnectionStatus() async {
    guard running, acceptingCommands else { return }
    let online = notificationReady || presenceReady
    state.status = online ? "online" : "error"
    state.lastError = online ? nil : "Computer offline. Reconnect to go online."
    await publish()
  }
  private func requestStateRefresh(generation current: Int, connection: Connection) {
    guard running, acceptingCommands, generation == current else { return }
    pendingStateRefresh = true
    guard stateTask == nil else { return }
    stateTask = Task { await self.synchronizeState(generation: current, connection: connection) }
  }
  private func synchronizeState(generation current: Int, connection: Connection) async {
    defer { if generation == current { stateTask = nil } }
    while running && generation == current {
      let trace = APIRequestTrace()
      do {
        pendingStateRefresh = false
        let advertised = await body()
        try checkGeneration(current)
        let response = try await request(
          connection.state, connection: connection, body: advertised, timeout: 10,
          generation: current, trace: trace)
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else {
          throw DesktopFailure("network_error", "Host state synchronization failed (HTTP \(response.status))")
        }
        let hostState = try response.decode(ComputerUseHostState.self)
        if let relays = hostState.irohRelays, !relays.isEmpty {
          await executor.node.setIrohRelays(relays, token: hostState.irohRelayToken)
        }
        stateDiagnostics.finish(outcome: .recovered, requests: operation.requests, operation: operation)
        await publish()
        if !pendingStateRefresh { return }
      } catch is CancellationError { return } catch {
        guard running, generation == current else { return }
        if await rejectAuthentication(error) { return }
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        stateDiagnostics.failed(error: error, requests: operation.requests, retryDelay: 0, operation: operation)
        state.lastError = error.localizedDescription
        await publish()
        return
      }
    }
  }
  private func rejectAuthentication(_ error: Error) async -> Bool {
    guard let failure = error as? DesktopFailure, failure.code == "unauthenticated" else {
      return false
    }
    stateDiagnostics.finish(outcome: .authorityRejected)
    running = false
    acceptingCommands = false
    await executor.stop()
    await stopNotifications()
    state.status = "error"
    state.authorityFailure = .authentication
    state.lastError = failure.message
    await publish()
    return true
  }
  private func rejectAuthority(_ response: APIResponse) async -> Bool {
    guard [401, 403, 409, 426].contains(response.status) else { return false }
    if Self.isInvalidIrohTransport(response) {
      return false
    }
    stateDiagnostics.finish(outcome: .authorityRejected, terminalStatus: response.status)
    if response.status == 426 {
      acceptingCommands = false
      await executor.terminateActivePipes()
      await stopNotifications()
      recordUpgradeRequirement(response)
      await publish()
      return true
    }
    running = false
    acceptingCommands = false
    await executor.stop()
    await stopNotifications()
    state.status = "error"
    state.authorityFailure =
      response.status == 401
      ? .authentication : response.status == 403 ? .permissionDenied : .connectionInvalid
    state.lastError =
      response.status == 426
      ? "This version of Okou must be updated."
      : "Computer Use authority is no longer valid. Go offline and reconnect."
    await publish()
    return true
  }
  private func recordUpgradeRequirement(_ response: APIResponse) {
    state.updateRequired = true
    state.minimumSupportedVersion =
      (try? response.decode(DesktopUpgradeRequired.self))?.minimumSupportedVersion
    state.lastError = "This version of Okou must be updated."
  }
  private func stopNotifications() async {
    notificationStops += 1
    defer { notificationStops -= 1 }
    presenceReady = false
    presenceTask?.cancel()
    presenceTask = nil
    notificationTask?.cancel()
    let task = notificationTask
    notificationTask = nil
    notificationReady = false
    // The Rust child owns the control socket and can admit wakes independently.
    await executor.node.stop()
    await task?.value
  }
  // Only these fixed routes may be invoked by the child. The Clerk credential stays here.
  private func handlePresenceRequest(
    _ message: JSONValue, generation current: Int, connection: Connection
  ) async {
    guard let id = message["id"].string else { return }
    let route: ApiRoute
    var body: JSONValue = .object([:])
    switch message["route"].string {
    case "v3Ready":
      presenceReady = true
      requestWorkspaceSync(generation: current, connection: connection)
      await publishConnectionStatus()
      return
    case "v3Offline":
      presenceReady = false
      await publishConnectionStatus()
      return
    case "accessChanged":
      requestAccessSync(generation: current, connection: connection)
      return
    case "updateRequested":
      await requestUpdate?()
      return
    case "workspacesChanged":
      requestWorkspaceSync(generation: current, connection: connection)
      return
    case "realtime-token":
      route = ApiRoutes.computerUseHostRealtimeToken(hostId: connection.hostId)
    case "v3-access":
      route = ApiRoutes.computerUseHostV3Access(hostId: connection.hostId)
    case "v3-pair":
      route = ApiRoutes.computerUseHostV3Pair(hostId: connection.hostId)
      body = .object(["ticketId": message["ticketId"]])
    default: return
    }
    let result = try? await request(
      route, connection: connection, body: body, timeout: 10, generation: current)
    guard generation == current, acceptingCommands, !Task.isCancelled else { return }
    await executor.node.respondToNode(id, body: result?.status == 200 ? result?.body ?? .null : .null)
  }

  private func nodeLoop(generation current: Int, connection: Connection) async {
    guard running, acceptingCommands, generation == current, !Task.isCancelled else { return }
    do {
      let response = try await request(
        ApiRoutes.computerUseHostRendezvous(hostId: connection.hostId), connection: connection,
        body: .object([:]), timeout: 10, generation: current)
      try checkGeneration(current)
      guard acceptingCommands, !Task.isCancelled else { return }
      if [401, 403, 409, 426].contains(response.status) {
        // Rejection stops the child. Do not wait on this loop from itself.
        notificationTask = nil
        _ = await rejectAuthority(response)
        return
      }
      guard response.status == 200, let events = await executor.node.rendezvous(response.body) else {
        throw DesktopFailure("network_error", "Node rendezvous unavailable")
      }
      for await event in events {
        guard running, acceptingCommands, generation == current, !Task.isCancelled else { return }
        switch event {
        case "ready":
          notificationReady = true
          requestStateRefresh(generation: current, connection: connection)
          if presenceTask == nil {
            requestWorkspaceSync(generation: current, connection: connection)
            requestAccessSync(generation: current, connection: connection)
          }
          await publishConnectionStatus()
        case ApiConstants.computerUseUpdateRequestedEvent:
          await requestUpdate?()
        case ApiConstants.computerUseAccessChangedEvent:
          requestAccessSync(generation: current, connection: connection)
        case ApiConstants.computerUseWorkspacesChangedEvent:
          requestWorkspaceSync(generation: current, connection: connection)
        default: break
        }
      }
    } catch is CancellationError { return }
    catch {
      guard running, acceptingCommands, generation == current else { return }
      if (error as? DesktopFailure)?.code == "unauthenticated" {
        notificationTask = nil
        _ = await rejectAuthentication(error)
        return
      }
    }
    guard running, acceptingCommands, generation == current, !Task.isCancelled else { return }
    notificationReady = false
    await publishConnectionStatus()
  }

  private func requestWorkspaceSync(generation current: Int, connection: Connection) {
    guard enableWorkspaceIndexing, running, acceptingCommands, generation == current else { return }
    pendingWorkspaceSync = true
    guard workspaceSyncTask == nil else { return }
    workspaceSyncTask = Task {
      await self.synchronizeWorkspaces(generation: current, connection: connection)
    }
  }

  private func synchronizeWorkspaces(generation current: Int, connection: Connection) async {
    defer { if generation == current { workspaceSyncTask = nil } }
    while running && acceptingCommands && generation == current {
      pendingWorkspaceSync = false
      do {
        let provider = tokenProvider
        let response = try await api.authenticatedRequest(
          ApiRoutes.computerUseHostWorkspaces(hostId: connection.hostId),
          body: nil,
          timeout: 10,
          tokenProvider: { forceRefresh in
            let token = try await provider(forceRefresh)
            try await self.checkGeneration(current)
            return token
          }
        )
        guard running, acceptingCommands, generation == current else { return }
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else { return }

        let targetList = try response.decode(ComputerUseHostWorkspaces.self)
        var mapping: [String: String] = [:]
        for item in targetList.workspaces {
          mapping[item.id] = item.path
        }
        await executor.node.updateWorkspaces(mapping)

        let scanner = skillScanner
        let personalScan = await Task.detached(priority: .utility) {
          scanner.scanPersonalSkills()
        }.value
        guard running, acceptingCommands, generation == current else { return }
        if personalScan.hash != targetList.personalSkillsHash {
          _ = try? await request(
            ApiRoutes.computerUseHostPersonalSkills(hostId: connection.hostId),
            connection: connection,
            body: .object([
              "skillsHash": .string(personalScan.hash),
              "skills": .array(personalScan.skills.map(\.jsonValue)),
            ]),
            timeout: 10,
            generation: current
          )
        }

        for workspace in targetList.workspaces {
          guard running, acceptingCommands, generation == current else { return }
          let wsPath = workspace.path
          let workspaceScan = await Task.detached(priority: .utility) {
            scanner.scanWorkspaceSkills(workspacePath: wsPath)
          }.value
          guard running, acceptingCommands, generation == current else { return }
          if workspaceScan.hash != workspace.skillsHash {
            _ = try? await request(
              ApiRoutes.computerUseHostWorkspaceSkills(
                hostId: connection.hostId, workspaceId: workspace.id),
              connection: connection,
              body: .object([
                "skillsHash": .string(workspaceScan.hash),
                "skills": .array(workspaceScan.skills.map(\.jsonValue)),
              ]),
              timeout: 10,
              generation: current
            )
          }
        }

        let nextWatched = scanner.watchedSkillDirectories(
          for: targetList.workspaces.map(\.path)
        )
        if nextWatched != watchedSkillPaths {
          skillWatcher?.stop()
          watchedSkillPaths = nextWatched
          skillWatcher = SkillDirectoryWatcher(paths: nextWatched) { [weak self] in
            Task {
              await self?.requestWorkspaceSync(generation: current, connection: connection)
            }
          }
        }
      } catch is CancellationError {
        return
      } catch {
        // Skill indexing is best-effort; do not disrupt command execution or presence.
      }
      if !pendingWorkspaceSync { return }
    }
  }

  public func refreshAccessState() async {
    guard presenceTask == nil, let connection, running, acceptingCommands else { return }
    requestAccessSync(generation: generation, connection: connection)
  }

  public enum AccessChange: Sendable {
    case device(RemoteDeviceAccessOption)
    case service(ServicePolicy.Service, ServiceAccessOption)
  }

  private func accessRequest(
    _ route: ApiRoute, body: JSONValue? = nil, generation current: Int, refreshToken: Bool = false
  ) async throws -> APIResponse {
    let provider = tokenProvider
    let response = try await api.authenticatedRequest(
      route, body: body, timeout: 10,
      tokenProvider: { forceRefresh in
        let token = try await provider(refreshToken || forceRefresh)
        try await self.checkGeneration(current)
        return token
      })
    try checkGeneration(current)
    guard (200..<300).contains(response.status) else {
      let message =
        (try? response.decode(ApiError.self))?.error.message
        ?? "Unable to update remote access (HTTP \(response.status))"
      throw DesktopFailure("network_error", message)
    }
    return response
  }

  public func updateAccess(
    _ change: AccessChange, reverify: @MainActor @Sendable () async throws -> Void
  ) async throws -> RemoteDeviceAccessState {
    guard let connection, running, acceptingCommands else {
      throw DesktopFailure("offline", "Go online before changing remote access")
    }
    let current = generation
    guard let access = state.accessState else {
      throw DesktopFailure("missing_device", "Unable to locate this Mac in remote devices")
    }
    let route: ApiRoute
    let granting: Bool
    switch change {
    case .device(let option) where access.services == nil:
      route = ApiRoutes.remoteDeviceSetAccess(deviceId: access.deviceId)
      granting = option != .off
    case .service(let service, let option) where service == access.accessTarget:
      route = ApiRoutes.remoteDeviceSetServiceAccess(deviceId: access.deviceId)
      granting = option != .ask && option != .deny
    default:
      throw DesktopFailure("access_changed", "Permissions changed. Check the current options.")
    }

    var verified = false
    if granting {
      let policy = try await accessRequest(ApiRoutes.orgReverification, generation: current)
      if try policy.decode(OrganizationReverification.self).required {
        try await reverify()
        verified = true
      }
    }
    // Verification may outlive the connection or a change to this Mac's permissions.
    try checkGeneration(current)
    try Task.checkCancellation()
    guard acceptingCommands, state.accessState == access else {
      throw DesktopFailure("access_changed", "Permissions changed. Check the current options.")
    }
    let body = switch change {
    case .device(let option): option.requestBody()
    case .service(let service, let option): option.requestBody(for: service)
    }
    let response = try await accessRequest(
      route, body: body, generation: current, refreshToken: verified)
    if case .service = change {
      // A 204 has no policy. Queue a directory read behind any in-flight pre-write snapshot.
      requestAccessSync(generation: current, connection: connection)
      let refreshed = await accessSyncTask?.value
      try checkGeneration(current)
      guard refreshed == true, let updated = state.accessState, updated.services != nil else {
        throw DesktopFailure("refresh_failed", "Permission saved. Couldn’t refresh permissions.")
      }
      return updated
    }
    let updated = RemoteDeviceAccessState(device: try response.decode(RemoteDevice.self))
    if state.accessState != updated {
      state.accessState = updated
      await publish()
    }
    return updated
  }

  private func requestAccessSync(generation current: Int, connection: Connection) {
    guard enableRemoteAccessSync, running, acceptingCommands, generation == current else { return }
    pendingAccessSync = true
    guard accessSyncTask == nil else { return }
    accessSyncTask = Task {
      await self.synchronizeAccessState(generation: current, connection: connection)
    }
  }

  private func synchronizeAccessState(generation current: Int, connection: Connection) async -> Bool {
    defer { if generation == current { accessSyncTask = nil } }
    while running && acceptingCommands && generation == current {
      pendingAccessSync = false
      let fetched = await fetchAccessState(generation: current, connection: connection)
      guard running, acceptingCommands, generation == current else { return false }
      if let fetched, state.accessState != fetched {
        state.accessState = fetched
        await publish()
      }
      if !pendingAccessSync { return fetched != nil }
    }
    return false
  }

  private func fetchAccessState(generation current: Int, connection: Connection) async
    -> RemoteDeviceAccessState?
  {
    do {
      let provider = tokenProvider
      let response = try await api.authenticatedRequest(
        ApiRoutes.remoteDevicesDirectory,
        body: nil,
        timeout: 10,
        tokenProvider: { forceRefresh in
          let token = try await provider(forceRefresh)
          try await self.checkGeneration(current)
          return token
        }
      )
      guard running, acceptingCommands, generation == current else { return nil }
      guard (200..<300).contains(response.status) else { return nil }
      let directory = try response.decode(RemoteDeviceDirectory.self)
      return RemoteDeviceAccessState.from(directory: directory, hostId: connection.hostId)
    } catch {
      // Remote access indicator sync is best-effort; never disrupt host liveness.
      return nil
    }
  }
}

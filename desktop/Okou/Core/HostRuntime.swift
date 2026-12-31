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
  public var connectionId: String?
  public var lastError: String?
  public var authorityFailure: HostAuthorityFailure?
  public var updateRequired = false
  public var minimumSupportedVersion: String?
  public var errors: [String] = []
  public var accessState: RemoteDeviceAccessState?
  public init() {}
}

public actor HostRuntime {
  private let api: APIClient
  private let node: NodeProcessManager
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
    let id: String
    let endpointId: String
    let channel: String
    init?(registration: ComputerUseHostRegistration) {
      guard !registration.v3Channel.isEmpty,
        UUID(uuidString: registration.hostId) != nil,
        !registration.endpointId.isEmpty
      else { return nil }
      id = registration.hostId
      endpointId = registration.endpointId
      channel = registration.v3Channel
    }
    func body(_ value: JSONValue, for route: ApiRoute) -> JSONValue {
      guard case .object(var fields) = value else { return value }
      // Access and skill routes still address the host in the path.
      if route == ApiRoutes.nodeV3State || route == ApiRoutes.nodeV3RealtimeToken
        || route == ApiRoutes.nodeV3Unregister
      {
        fields["hostId"] = .string(id)
      }
      fields["endpointId"] = .string(endpointId)
      return .object(fields)
    }
    var stopBody: JSONValue { body(.object([:]), for: ApiRoutes.nodeV3Unregister) }
  }
  private var connection: Connection?
  private var stateTask: Task<Void, Never>?
  private var lastObservedState: JSONValue?
  private var pendingStateRefresh = false
  private var stateDiagnostics = HostRequestDiagnostics()
  private var presenceTask: Task<Void, Never>?
  private var agentReadyTask: Task<Void, Never>?
  private var presenceStops = 0
  private var workspaceSyncTask: Task<Void, Never>?
  private var pendingWorkspaceSync = false
  private var accessSyncTask: Task<Bool, Never>?
  private var pendingAccessSync = false
  private var skillWatcher: SkillDirectoryWatcher?
  private var watchedSkillPaths: [String] = []
  private var presenceReady = false
  private var stopTask: Task<Void, Never>?
  private var registrationTask: (generation: Int, task: Task<Void, Error>)?
  private var registrationRetry: Task<Void, Never>?
  private let registrationRetryDelay: Duration
  private var state = RuntimeState()
  private var permissions: JSONValue = .object([
    "accessibility": .bool(false), "screenRecording": .bool(false),
  ])

  public init(
    api: APIClient, node: NodeProcessManager, installationId: String, hostName: String,
    version: String,
    enableWorkspaceIndexing: Bool = false,
    enableRemoteAccessSync: Bool = false,
    registrationRetryDelay: Duration = .seconds(30),
    requestUpdate: (@MainActor @Sendable () -> Void)? = nil,
    tokenProvider: @escaping @Sendable (Bool) async throws -> String,
    onChange: @escaping @MainActor @Sendable (RuntimeState) -> Void
  ) {
    self.api = api
    self.node = node
    self.enableWorkspaceIndexing = enableWorkspaceIndexing
    self.enableRemoteAccessSync = enableRemoteAccessSync
    self.registrationRetryDelay = registrationRetryDelay
    self.requestUpdate = requestUpdate
    self.installationId = installationId
    self.hostName = hostName
    self.version = version
    self.tokenProvider = tokenProvider
    self.onChange = onChange
  }
  public func updatePermissions(_ value: JSONValue) async {
    permissions = value
    await node.updatePermissions(value)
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
  private func body(refreshIrohProof: Bool = true, registering: Bool = false) async -> JSONValue {
    let irohTransport: JSONValue? =
      refreshIrohProof
      ? await node.freshIrohTransport()
      : await node.irohTransport
    var capabilities = await node.supportedCapabilities()
    if requestUpdate != nil { capabilities.append("node.update.v1") }
    if capabilities.contains(NodeProcessManager.nodeTunnelV3Capability) {
      capabilities.append("node.v3.presence.v1")
    }
    var fields: [String: JSONValue] = [
      "installationId": .string(installationId), "hostName": .string(hostName),
      "appVersion": .string(version),
      "osVersion": .string(ProcessInfo.processInfo.operatingSystemVersionString),
      "supportedCapabilities": .strings(capabilities),
      "hasLocalAgentSession": .bool(await node.hasLocalAgentSession),
      "permissions": permissions,
    ]
    if case .object(var transport) = irohTransport {
      if registering { transport["endpointRegistration"] = .bool(true) }
      fields["irohTransport"] = .object(transport)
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
      route, body: connection.body(body, for: route), timeout: timeout, trace: trace,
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
    guard !running, stopTask == nil, presenceStops == 0 else { return }
    registrationRetry?.cancel()
    registrationRetry = nil
    generation += 1
    state.authorityFailure = nil
    let current = generation
    running = true
    acceptingCommands = true
    state.status = "connecting"
    state.lastError = nil
    state.updateRequired = false
    state.minimumSupportedVersion = nil
    await node.setReadinessObserver { [weak self] in
      await self?.refreshAdvertisement()
    }
    await node.setRelayRefreshObserver { [weak self] in
      await self?.refreshIrohRelay()
    }
    await node.setInstallationId(installationId)
    await node.updatePermissions(permissions)
    guard running, current == generation else { return }
    await node.start()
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
      await node.stop()
      guard generation == current, stopTask == nil else { return }
      state.status = "error"
      state.lastError = error.localizedDescription
      // Recover an unattended Mac without periodically refreshing its account.
      if HostRequestDiagnostics.retryableTransportError(error) {
        registrationRetry = Task {
          do { try await Task.sleep(for: registrationRetryDelay) } catch { return }
          guard generation == current, !Task.isCancelled else { return }
          registrationRetry = nil
          await start()
        }
      }
      await publish()
    }
  }
  private func register(generation current: Int) async throws {
    let advertised = await body(registering: true)
    try checkGeneration(current)
    if advertised["irohTransport"]["endpointId"].string == nil {
      throw DesktopFailure("network_error", "The local Node has not provided its endpoint.")
    }
    let provider = tokenProvider
    let response = try await api.authenticatedRequest(
      ApiRoutes.nodeV3Register, body: advertised, timeout: 10,
      tokenProvider: { forceRefresh in
        let token = try await provider(forceRefresh)
        try await self.checkGeneration(current)
        return token
      })
    guard running, current == generation else {
      if let lateConnection = parsedConnection(response) {
        _ = try? await api.authenticatedRequest(
          ApiRoutes.nodeV3Unregister, body: lateConnection.stopBody,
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
        HostRequestDiagnostics.retryableStatus(response.status) ? "network_error" : "invalid_response",
        "Unable to register Computer Use host (HTTP \(response.status))")
    }
    let registration = try response.decode(ComputerUseHostRegistration.self)
    guard let connection = Connection(registration: registration),
      connection.endpointId == advertised["irohTransport"]["endpointId"].string
    else {
      throw DesktopFailure("invalid_response", "Host registration response is missing its identity")
    }
    self.connection = connection
    await node.setConnectionId(connection.id)
    let requests = await node.startPresence(connection.channel, endpointId: connection.endpointId)
    presenceTask = Task {
      for await message in requests {
        guard !Task.isCancelled, generation == current, acceptingCommands else { return }
        await handlePresenceRequest(message, generation: current, connection: connection)
      }
    }
    if let relays = registration.irohRelays, !relays.isEmpty {
      await node.setIrohRelays(relays, token: registration.irohRelayToken)
    }
    lastObservedState = advertisedFingerprint(advertised)
    state.connectionId = connection.id
    state.status = "connecting"
    state.lastError = nil
    await publish()
    guard running, acceptingCommands, generation == current else { return }
    await refreshAdvertisement()
  }
  public func waitForUpdateWindow() async -> Bool {
    await node.waitForUpdateWindow()
  }

  public func stop() async {
    registrationRetry?.cancel()
    registrationRetry = nil
    if let stopTask {
      await stopTask.value
      return
    }
    // Stopping the child resumes pending starts before the child has exited.
    // Retire startup first so those callers cannot register a draining host.
    if connection == nil {
      running = false
      generation += 1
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
    await stopPresence()
    await publish()
    // A delayed registration owns its late-connection cleanup. Wait for that
    // request before allowing application termination to discard its result.
    _ = try? await registrationTask?.task.value
    running = false
    generation += 1
    stateTask?.cancel()
    clearRegistrationTasks()
    stateDiagnostics.finish(outcome: .stopped)
    if let connection {
      do {
        let response = try await api.authenticatedRequest(
          ApiRoutes.nodeV3Unregister, body: connection.stopBody, timeout: 5,
          tokenProvider: tokenProvider)
        if response.status != 401 && !(200..<300).contains(response.status) {
          throw DesktopFailure("network_error", "Unable to stop host (HTTP \(response.status))")
        }
      } catch { state.errors.append(error.localizedDescription) }
    }
    connection = nil
    state.status = "offline"
    state.connectionId = nil
    state.accessState = nil
    await publish()
  }
  private func clearRegistrationTasks() {
    agentReadyTask?.cancel()
    agentReadyTask = nil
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
  }
  private func publishConnectionStatus() async {
    guard running, acceptingCommands else { return }
    state.status = presenceReady ? "online" : "error"
    state.lastError = presenceReady ? nil : String(localized: "Connection lost. Reconnect to continue.")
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
        guard acceptingCommands, stopTask == nil else { return }
        if let endpoint = advertised["irohTransport"]["endpointId"].string,
          connection.endpointId != endpoint
        {
          // The child has already restarted. Register its new endpoint before
          // joining presence. Retire work owned by the exited child.
          presenceTask?.cancel()
          presenceTask = nil
          presenceReady = false
          clearRegistrationTasks()
          self.connection = nil
          running = false
          await start()
          return
        }
        let response = try await request(
          ApiRoutes.nodeV3State, connection: connection, body: advertised, timeout: 10,
          generation: current, trace: trace)
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else {
          throw DesktopFailure("network_error", "Host state synchronization failed (HTTP \(response.status))")
        }
        let hostState = try response.decode(ComputerUseHostState.self)
        if let relays = hostState.irohRelays, !relays.isEmpty {
          await node.setIrohRelays(relays, token: hostState.irohRelayToken)
        }
        stateDiagnostics.finish(outcome: .recovered, requests: operation.requests, operation: operation)
        await publish()
      } catch is CancellationError { return } catch {
        guard running, generation == current else { return }
        if await rejectAuthentication(error) { return }
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        stateDiagnostics.failed(error: error, requests: operation.requests, retryDelay: 0, operation: operation)
        state.lastError = error.localizedDescription
        await publish()
      }
      // A replacement child may have announced itself during the previous request.
      // Only a new observation or relay refresh can schedule another pass.
      if !pendingStateRefresh { return }
    }
  }
  private func rejectAuthentication(_ error: Error) async -> Bool {
    guard let failure = error as? DesktopFailure, failure.code == "unauthenticated" else {
      return false
    }
    stateDiagnostics.finish(outcome: .authorityRejected)
    running = false
    acceptingCommands = false
    await node.revokeAccess()
    await stopPresence()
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
    let upgradeRequired = response.status == 426
    if !upgradeRequired { running = false }
    acceptingCommands = false
    await node.revokeAccess()
    await stopPresence()
    if upgradeRequired {
      recordUpgradeRequirement(response)
    } else {
      state.status = "error"
      state.authorityFailure =
        response.status == 401
        ? .authentication : response.status == 403 ? .permissionDenied : .connectionInvalid
      state.lastError = "Computer Use authority is no longer valid. Reconnect to continue."
    }
    await publish()
    return true
  }
  private func recordUpgradeRequirement(_ response: APIResponse) {
    state.updateRequired = true
    state.minimumSupportedVersion =
      (try? response.decode(DesktopUpgradeRequired.self))?.minimumSupportedVersion
    state.lastError = "This version of Okou must be updated."
  }
  private func stopPresence() async {
    presenceStops += 1
    defer { presenceStops -= 1 }
    presenceReady = false
    presenceTask?.cancel()
    presenceTask = nil
    await node.stop()
  }
  // Only these fixed routes may be invoked by the child. The Clerk credential stays here.
  private func handlePresenceRequest(
    _ message: JSONValue, generation current: Int, connection: Connection
  ) async {
    guard let id = message["id"].string else { return }
    let route: ApiRoute
    switch message["route"].string {
    case "v3Ready":
      presenceReady = true
      // Keep best-effort directory notices off the node's access-request loop.
      agentReadyTask?.cancel()
      agentReadyTask = Task {
        guard await node.hasLocalAgentSession, !Task.isCancelled, generation == current else { return }
        _ = try? await request(
          ApiRoutes.computerUseHostAgentReady(hostId: connection.id),
          connection: connection, body: .object([:]), timeout: 5, generation: current)
      }
      requestWorkspaceSync(generation: current, connection: connection)
      await publishConnectionStatus()
      return
    case "v3Offline":
      agentReadyTask?.cancel()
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
    case "ticket-keys":
      // Let the existing preview client scope its header. This public route needs no Clerk token.
      let response = try? await api.request(ApiRoutes.nodeTunnelKeys, timeout: 8)
      guard generation == current, acceptingCommands, !Task.isCancelled else { return }
      let keys = response?.status == 200 ? response?.body["keys"].array : nil
      await node.respondToNode(id, body: keys.map { .object(["keys": .array($0)]) } ?? .null)
      return
    case "realtime-token":
      route = ApiRoutes.nodeV3RealtimeToken
    case "v3-access":
      route = ApiRoutes.computerUseHostV3Access(hostId: connection.id)
    default: return
    }
    do {
      let result = try await request(
        route, connection: connection, body: .object([:]), timeout: 10, generation: current)
      guard generation == current, acceptingCommands, !Task.isCancelled else { return }
      if await rejectAuthority(result) { return }
      await node.respondToNode(id, body: result.status == 200 ? result.body : .null)
    } catch {
      guard generation == current, acceptingCommands, !Task.isCancelled else { return }
      if await rejectAuthentication(error) { return }
      await node.respondToNode(id, body: .null)
    }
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
          ApiRoutes.computerUseHostWorkspaces(hostId: connection.id),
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
        await node.updateWorkspaces(mapping)

        let scanner = skillScanner
        let personalScan = await Task.detached(priority: .utility) {
          scanner.scanPersonalSkills()
        }.value
        guard running, acceptingCommands, generation == current else { return }
        if personalScan.hash != targetList.personalSkillsHash {
          _ = try? await request(
            ApiRoutes.computerUseHostPersonalSkills(hostId: connection.id),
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
                hostId: connection.id, workspaceId: workspace.id),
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
    guard let connection, running, acceptingCommands else { return }
    requestAccessSync(generation: generation, connection: connection)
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
    _ option: ServiceAccessOption, reverify: @MainActor @Sendable () async throws -> Void
  ) async throws -> RemoteDeviceAccessState {
    guard let connection, running, acceptingCommands else {
      throw DesktopFailure("offline", "Reconnect before changing remote access")
    }
    let current = generation
    guard let access = state.accessState else {
      throw DesktopFailure("missing_device", "Unable to locate this Mac in remote devices")
    }
    guard !access.services.isEmpty, access.serviceOptions.contains(option) else {
      throw DesktopFailure("access_changed", "Permissions changed. Check the current options.")
    }

    var verified = false
    if option != .ask && option != .deny {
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
    _ = try await accessRequest(
      ApiRoutes.remoteDeviceSetServiceAccess(deviceId: access.deviceId),
      body: option.requestBody(), generation: current, refreshToken: verified)
    // A 204 has no policy. Queue a directory read behind any in-flight pre-write snapshot.
    requestAccessSync(generation: current, connection: connection)
    let refreshed = await accessSyncTask?.value
    try checkGeneration(current)
    guard refreshed == true, let updated = state.accessState, !updated.services.isEmpty else {
      throw DesktopFailure("refresh_failed", "Permission saved. Couldn’t refresh permissions.")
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
      return RemoteDeviceAccessState.from(directory: directory, connectionId: connection.id)
    } catch {
      // Remote access indicator sync is best-effort; never disrupt host liveness.
      return nil
    }
  }
}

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

public struct CommandLog: Identifiable, Sendable {
  public let id: String
  public let kind: String
  public let payload: JSONValue
  public let startedAt: Date
  public var completedAt: Date?
  public var response: JSONValue?
  public let threadId: String?
  public let threadTitle: String?
  public var status: String { response?["status"].string ?? "running" }

  public init(
    id: String,
    kind: String,
    payload: JSONValue,
    startedAt: Date,
    completedAt: Date? = nil,
    response: JSONValue? = nil,
    threadId: String? = nil,
    threadTitle: String? = nil
  ) {
    self.id = id
    self.kind = kind
    self.payload = payload
    self.startedAt = startedAt
    self.completedAt = completedAt
    self.response = response
    self.threadId = threadId
    self.threadTitle = threadTitle
  }
}

public enum HostAuthorityFailure: Sendable {
  case authentication, permissionDenied, connectionInvalid
}

public struct RuntimeState: Sendable {
  public var status = "offline"
  public var hostId: String?
  public var lastHeartbeat: Date?
  public var usesPresence = false
  public var lastCommand: Date?
  public var lastError: String?
  public var authorityFailure: HostAuthorityFailure?
  public var updateRequired = false
  public var minimumSupportedVersion: String?
  public var recoveryAttempt = 0
  public var retryAt: Date?
  public var commands: [CommandLog] = []
  public var errors: [String] = []
  public var accessState: RemoteDeviceAccessState?
  public init() {}
  public var busy: Bool { commands.contains { $0.response == nil } }
  public var shouldDeferUpdate: Bool {
    busy || lastCommand.map { Date().timeIntervalSince($0) < 1800 } == true
  }
}

public actor HostRuntime {
  private let api: APIClient
  private let executor: CommandExecutor
  private let notifications: any CommandNotifications
  private let enableWorkspaceIndexing: Bool
  private let enableRemoteAccessSync: Bool
  private let skillScanner = WorkspaceSkillScanner()
  private let loopbackServer: LocalLoopbackServer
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
    let usesPresence: Bool
    let channelName: String
    init?(registration: ComputerUseHostRegistration) {
      guard UUID(uuidString: registration.hostId) != nil, registration.connectionGeneration > 0
      else { return nil }
      hostId = registration.hostId
      generation = registration.connectionGeneration
      // New Desktop -> old API compatibility (#45809). Remove this negotiation
      // and its legacy heartbeat loop after pre-presence APIs have drained and
      // are no longer supported rollback targets.
      usesPresence = registration.livenessMode?.rawValue == "presence"
      channelName = registration.commandNotifications.channelName
    }
    func body(_ value: JSONValue) -> JSONValue {
      guard case .object(var fields) = value else { return value }
      fields["connectionGeneration"] = .number(Double(generation))
      return .object(fields)
    }
    var heartbeat: ApiRoute { ApiRoutes.computerUseHostHeartbeat(hostId: hostId) }
    var state: ApiRoute { ApiRoutes.computerUseHostState(hostId: hostId) }
    var realtimeToken: ApiRoute { ApiRoutes.computerUseHostRealtimeToken(hostId: hostId) }
    var stop: ApiRoute { ApiRoutes.computerUseHostStop(hostId: hostId) }
    var nextCommand: ApiRoute { ApiRoutes.computerUseHostCommandNext(hostId: hostId) }
    func complete(commandId: String) -> ApiRoute {
      ApiRoutes.computerUseHostCommandComplete(hostId: hostId, commandId: commandId)
    }
  }
  private var connection: Connection?
  private var heartbeatTask: Task<Void, Never>?
  private var stateTask: Task<Void, Never>?
  private var lastAdvertisedState: JSONValue?
  private var pendingStateRefresh = false
  private var heartbeatDiagnostics = HostRequestDiagnostics()
  private var stateDiagnostics = HostRequestDiagnostics(request: .state)
  private var notificationReady = false
  private var notificationTask: Task<Void, Never>?
  private var notificationReports: [UUID: Task<Void, Never>] = [:]
  private var notificationStops = 0
  private var drainTask: Task<Void, Never>?
  private var commandRetryTask: Task<Void, Never>?
  private var pendingRefresh = false
  private var commandRecoveryAttempt = 0
  private var workspaceSyncTask: Task<Void, Never>?
  private var pendingWorkspaceSync = false
  private var accessSyncTask: Task<Void, Never>?
  private var pendingAccessSync = false
  private var skillWatcher: SkillDirectoryWatcher?
  private var watchedSkillPaths: [String] = []
  private enum RecoverySource: Equatable {
    case registration, heartbeat, state, commands, notifications
  }
  private struct Recovery {
    let source: RecoverySource
    let message: String
    let attempt: Int
    let retryAt: Date?
  }
  private var recoveries: [Recovery] = []
  private var stopTask: Task<Void, Never>?
  private var registrationTask: (generation: Int, task: Task<Void, Error>)?
  private var state = RuntimeState()
  private var permissions: JSONValue = .object([
    "accessibility": .bool(false), "screenRecording": .bool(false),
  ])

  public init(
    api: APIClient, executor: CommandExecutor, installationId: String, hostName: String,
    version: String,
    notifications: any CommandNotifications,
    enableWorkspaceIndexing: Bool = false,
    enableRemoteAccessSync: Bool = false,
    helpersDirectory: URL? = nil,
    tokenProvider: @escaping @Sendable (Bool) async throws -> String,
    onChange: @escaping @MainActor @Sendable (RuntimeState) -> Void
  ) {
    self.api = api
    self.executor = executor
    self.notifications = notifications
    self.enableWorkspaceIndexing = enableWorkspaceIndexing
    self.enableRemoteAccessSync = enableRemoteAccessSync
    self.loopbackServer = LocalLoopbackServer(
      directories: executor.directories,
      fileIndex: WorkspaceFileIndex(
        ripgrepExecutable: helpersDirectory?.appendingPathComponent("rg").path
      ),
      appVersion: version
    )
    self.installationId = installationId
    self.hostName = hostName
    self.version = version
    self.tokenProvider = tokenProvider
    self.onChange = onChange
  }
  public func updatePermissions(_ value: JSONValue) async {
    permissions = value
    await refreshAdvertisement()
  }
  public func refreshAdvertisement() async {
    guard let connection, connection.usesPresence, running, acceptingCommands else { return }
    let current = generation
    if await body() != lastAdvertisedState {
      requestStateRefresh(generation: current, connection: connection)
    }
  }
  private func body() async -> JSONValue {
    var fields: [String: JSONValue] = [
      "installationId": .string(installationId), "hostName": .string(hostName),
      "appVersion": .string(version),
      "osVersion": .string(ProcessInfo.processInfo.operatingSystemVersionString),
      "supportedCapabilities": .strings(await executor.supportedCapabilities()),
      "permissions": permissions,
    ]
    if let local = await loopbackServer.currentEndpoint() {
      fields["localPort"] = .number(Double(local.port))
      fields["localToken"] = .string(local.token)
    }
    return .object(fields)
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
    guard !running, stopTask == nil, notificationStops == 0, drainTask == nil else { return }
    generation += 1
    state.authorityFailure = nil
    let current = generation
    running = true
    acceptingCommands = true
    recoveries.removeAll()
    state.status = "connecting"
    state.lastError = nil
    state.updateRequired = false
    state.minimumSupportedVersion = nil
    if enableWorkspaceIndexing {
      _ = await loopbackServer.start()
    }
    await publish()
    var attempt = 0
    while running && current == generation {
      do {
        let registering = Task { try await self.register(generation: current) }
        registrationTask = (current, registering)
        do { try await registering.value } catch {
          if registrationTask?.generation == current { registrationTask = nil }
          throw error
        }
        if registrationTask?.generation == current { registrationTask = nil }
        return
      } catch is CancellationError { return } catch {
        guard running, current == generation else { return }
        if await rejectAuthentication(error) { return }
        attempt += 1
        await recover(error, attempt: attempt, source: .registration)
        try? await Task.sleep(for: .seconds(delay(attempt)))
      }
    }
  }
  private func register(generation current: Int) async throws {
    let advertised = await body()
    var registrationBody = advertised
    registrationBody["livenessMode"] = .string("presence")
    registrationBody["presenceOnly"] = .bool(true)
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
      if response.status == 426 { recordUpgradeRequirement(response) }
      if [401, 403, 404, 409, 426].contains(response.status) {
        running = false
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
    await loopbackServer.setHostId(connection.hostId)
    lastAdvertisedState = advertised
    let notifications = registration.commandNotifications
    state.hostId = connection.hostId
    state.usesPresence = connection.usesPresence
    notificationReady = false
    state.status = connection.usesPresence ? "connecting" : "online"
    state.lastHeartbeat = Date()
    state.lastError = nil
    state.recoveryAttempt = 0
    state.retryAt = nil
    recoveries.removeAll()
    await publish()
    guard running, acceptingCommands, generation == current else { return }
    if connection.usesPresence {
      await refreshAdvertisement()
    } else {
      heartbeatTask = Task { await self.heartbeatLoop(generation: current, connection: connection) }
    }
    let subscription = CommandNotificationSubscription(
      channelName: notifications.channelName, eventName: notifications.eventName,
      presenceEnabled: connection.usesPresence)
    notificationTask = Task {
      await self.notificationLoop(
        subscription: subscription, generation: current, connection: connection)
    }
    requestWorkspaceSync(generation: current, connection: connection)
    requestAccessSync(generation: current, connection: connection)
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
    await executor.retireShellSessions()
    await publish()
    await stopNotifications()
    // Keep heartbeats alive while an existing command drains; its Clerk
    // session must remain available until the completion report has been sent.
    if connection == nil {
      running = false
      generation += 1
    }
    // A delayed registration owns its late-connection cleanup. Wait for that
    // request before allowing application termination to discard its result.
    _ = try? await registrationTask?.task.value
    // Let an already claimed command finish and report before stopping its
    // host. A stopped generation cannot claim or dispatch another action.
    let draining = drainTask
    await draining?.value
    drainTask = nil
    pendingRefresh = false
    commandRecoveryAttempt = 0
    recoveries.removeAll()
    running = false
    generation += 1
    heartbeatTask?.cancel()
    heartbeatTask = nil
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
    await loopbackServer.stop()
    lastAdvertisedState = nil
    pendingStateRefresh = false
    heartbeatDiagnostics.finish(outcome: .stopped)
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
  private func delay(_ attempt: Int) -> Double { min(60, 2 * pow(2, Double(min(attempt - 1, 5)))) }
  private func setRecovery(
    _ source: RecoverySource, message: String, attempt: Int = 0, retryAt: Date? = nil
  ) {
    recoveries.removeAll { $0.source == source }
    recoveries.append(Recovery(source: source, message: message, attempt: attempt, retryAt: retryAt))
    refreshRecoveryState()
  }
  private func clearRecovery(_ source: RecoverySource) {
    recoveries.removeAll { $0.source == source }
    refreshRecoveryState()
  }
  private func refreshRecoveryState() {
    guard running, acceptingCommands else { return }
    let recovery = recoveries.last
    state.status = recovery != nil || (connection?.usesPresence == true && !notificationReady)
      ? "recovering" : "online"
    state.lastError = recovery?.message
    state.recoveryAttempt = recovery?.attempt ?? 0
    state.retryAt = recovery?.retryAt
  }
  private func recover(_ error: Error, attempt: Int, source: RecoverySource) async {
    setRecovery(
      source, message: error.localizedDescription, attempt: attempt,
      retryAt: Date().addingTimeInterval(delay(attempt)))
    state.errors.insert(
      "\(ISO8601DateFormatter().string(from: Date())) \(error.localizedDescription)", at: 0)
    state.errors = Array(state.errors.prefix(50))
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
    var attempt = 0
    while running && generation == current {
      let trace = APIRequestTrace()
      do {
        pendingStateRefresh = false
        let advertised = await body()
        let response = try await request(
          connection.state, connection: connection, body: advertised, timeout: 10, generation: current, trace: trace)
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else {
          throw DesktopFailure("network_error", "Host state synchronization failed (HTTP \(response.status))")
        }
        let result = try response.decode(ComputerUseHostHeartbeat.self)
        stateDiagnostics.finish(outcome: .recovered, requests: operation.requests, operation: operation)
        await notifications.setAvailable(true, channelName: connection.channelName)
        guard running, generation == current else { return }
        lastAdvertisedState = advertised
        state.lastHeartbeat = Date()
        clearRecovery(.state)
        if result.hasPendingCommands { requestCommandRefresh(generation: current, connection: connection) }
        await publish()
        attempt = 0
        if !pendingStateRefresh { return }
      } catch is CancellationError { return } catch {
        guard running, generation == current else { return }
        if await rejectAuthentication(error) { return }
        await notifications.setAvailable(false, channelName: connection.channelName)
        guard running, generation == current else { return }
        attempt += 1
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        stateDiagnostics.failed(error: error, requests: operation.requests, retryDelay: delay(attempt), operation: operation)
        await recover(error, attempt: attempt, source: .state)
        do { try await Task.sleep(for: .seconds(delay(attempt))) } catch { return }
      }
    }
  }
  private func heartbeatLoop(generation current: Int, connection: Connection) async {
    var attempt = 0
    var wait: Double = 2
    while running && generation == current {
      let trace = APIRequestTrace()
      do {
        try await Task.sleep(for: .seconds(wait))
        try Task.checkCancellation()
        guard running, generation == current else { return }
        let response = try await request(
          connection.heartbeat, connection: connection, body: await body(), timeout: 10,
          generation: current, trace: trace)
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else {
          throw DesktopFailure("network_error", "Heartbeat failed (HTTP \(response.status))")
        }
        let heartbeat = try response.decode(ComputerUseHostHeartbeat.self)
        heartbeatDiagnostics.finish(
          outcome: .recovered, requests: operation.requests, operation: operation)
        state.lastHeartbeat = Date()
        clearRecovery(.heartbeat)
        attempt = 0
        wait = 15
        if heartbeat.hasPendingCommands {
          requestCommandRefresh(generation: current, connection: connection)
        }
        await publish()
      } catch is CancellationError { return } catch {
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        if await rejectAuthentication(error) { return }
        attempt += 1
        wait = delay(attempt)
        heartbeatDiagnostics.failed(
          error: error, requests: operation.requests, retryDelay: wait, operation: operation)
        await recover(error, attempt: attempt, source: .heartbeat)
      }
    }
  }
  private func rejectAuthentication(_ error: Error) async -> Bool {
    guard let failure = error as? DesktopFailure, failure.code == "unauthenticated" else {
      return false
    }
    heartbeatDiagnostics.finish(outcome: .authorityRejected)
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
    heartbeatDiagnostics.finish(outcome: .authorityRejected, terminalStatus: response.status)
    stateDiagnostics.finish(outcome: .authorityRejected, terminalStatus: response.status)
    if response.status == 426 {
      // Close admission without invalidating completion reports for claimed work.
      acceptingCommands = false
      await executor.retireShellSessions()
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
    commandRetryTask?.cancel()
    commandRetryTask = nil
    notificationTask?.cancel()
    let task = notificationTask
    notificationTask = nil
    notificationReady = false
    await notifications.stop()
    await task?.value
    let reports = Array(notificationReports.values)
    notificationReports.removeAll()
    for report in reports { report.cancel() }
    for report in reports { await report.value }
  }
  private func notificationLoop(
    subscription: CommandNotificationSubscription, generation current: Int, connection: Connection
  ) async {
    do {
      let api = api
      let provider = tokenProvider
      let events = try await notifications.start(
        subscription: subscription,
        tokenProvider: {
          let response = try await api.authenticatedRequest(
            connection.usesPresence ? connection.realtimeToken : ApiRoutes.platformRealtimeJwt,
            body: connection.usesPresence ? connection.body(.object([:])) : nil, timeout: 10,
            tokenProvider: { forceRefresh in
              let token = try await provider(forceRefresh)
              try await self.checkGeneration(current)
              return token
            })
          try await self.checkGeneration(current)
          guard (200..<300).contains(response.status) else {
            if connection.usesPresence {
              await self.requestStateRefresh(generation: current, connection: connection)
            }
            throw DesktopFailure(
              "network_error", "Realtime authentication failed (HTTP \(response.status))")
          }
          return response.body
        })
      for await event in events {
        guard !Task.isCancelled, running, acceptingCommands, generation == current else { return }
        switch event {
        case .ready:
          notificationReady = true
          recoveries.removeAll { $0.source == .notifications }
          if connection.usesPresence { requestStateRefresh(generation: current, connection: connection) }
          requestCommandRefresh(generation: current, connection: connection)
          requestWorkspaceSync(generation: current, connection: connection)
          requestAccessSync(generation: current, connection: connection)
          scheduleNotificationReport("ready", connection: connection)
        case .refresh:
          requestCommandRefresh(generation: current, connection: connection)
        case .pipeWake(let payload):
          // Launch direct pipe hosts concurrently in the background so multiple
          // runs never block each other or the legacy command drain loop.
          let executor = self.executor
          Task {
            _ = await executor.handlePipeWake(payload)
          }
        case .accessChanged:
          requestAccessSync(generation: current, connection: connection)
        case .accessRevoked:
          await executor.retireShellSessions(reason: "access_revoked")
          await refreshAdvertisement()
          requestAccessSync(generation: current, connection: connection)
        case .workspacesChanged:
          requestWorkspaceSync(generation: current, connection: connection)
        case .unavailable(let message, let code):
          notificationReady = false
          if connection.usesPresence {
            setRecovery(.notifications, message: message)
          }
          state.errors.insert(message, at: 0)
          state.errors = Array(state.errors.prefix(50))
          await publish()
          scheduleNotificationReport("unavailable", reasonCode: code, connection: connection)
        }
      }
    } catch is CancellationError {
    } catch {
      guard running, acceptingCommands, generation == current else { return }
      notificationReady = false
      if connection.usesPresence {
        setRecovery(.notifications, message: error.localizedDescription)
      }
      state.errors.insert(error.localizedDescription, at: 0)
      state.errors = Array(state.errors.prefix(50))
      await publish()
    }
  }
  private func scheduleNotificationReport(
    _ event: String, reasonCode: Int? = nil, connection: Connection
  ) {
    guard connection.usesPresence else { return }
    let id = UUID()
    notificationReports[id] = Task {
      await self.reportNotificationEvent(event, reasonCode: reasonCode, connection: connection)
      self.notificationReports[id] = nil
    }
  }
  private func reportNotificationEvent(
    _ event: String, reasonCode: Int? = nil, connection: Connection
  ) async {
    guard connection.usesPresence else { return }
    var fields: [String: JSONValue] = ["event": .string(event)]
    if let reasonCode { fields["reasonCode"] = .number(Double(reasonCode)) }
    // Transition-only diagnostics are best effort: they never renew liveness,
    // delay command dispatch, or cause another recovery/request loop.
    _ = try? await api.authenticatedRequest(
      ApiRoutes.computerUseHostConnectionEvent(hostId: connection.hostId),
      body: connection.body(.object(fields)), timeout: 3, tokenProvider: tokenProvider)
  }
  private func requestCommandRefresh(generation current: Int, connection: Connection) {
    guard running, acceptingCommands, generation == current else { return }
    guard !connection.usesPresence || notificationReady else { return }
    pendingRefresh = true
    guard drainTask == nil, commandRetryTask == nil else { return }
    drainTask = Task { await self.drainCommands(generation: current, connection: connection) }
  }
  private func commandRequestRecovered(generation current: Int) async {
    guard generation == current else { return }
    guard recoveries.contains(where: { $0.source == .commands }) else { return }
    clearRecovery(.commands)
    await publish()
  }
  private func drainCommands(generation current: Int, connection: Connection) async {
    defer { if generation == current { drainTask = nil } }
    while running && acceptingCommands && generation == current {
      guard !connection.usesPresence || notificationReady else { return }
      do {
        pendingRefresh = false
        let claimStarted = ContinuousClock.now
        let response = try await request(
          connection.nextCommand, connection: connection,
          body: .object(["supportedCapabilities": .strings(await executor.supportedCapabilities())]
          ),
          timeout: 5, generation: current)
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else {
          throw DesktopFailure("network_error", "Command claim failed (HTTP \(response.status))")
        }
        let claim = try response.decode(ComputerUseCommandClaim.self)
        await commandRequestRecovered(generation: current)
        switch claim {
        case .command(let command):
          // A late successful claim still owns a completion report,
          // even when logout/stop retired its local execution grant.
          var result: JSONValue
          if running && acceptingCommands && generation == current {
            state.commands.insert(
              CommandLog(
                id: command.id, kind: command.kind.rawValue,
                payload: try JSONValue(encoding: command.payload),
                startedAt: Date(),
                threadId: command.threadId,
                threadTitle: command.threadTitle), at: 0)
            state.commands = Array(state.commands.prefix(100))
            state.lastCommand = Date()
            await publish()
            result = await executor.execute(command, claimStarted: claimStarted)
            if let index = state.commands.firstIndex(where: { $0.id == command.id }) {
              state.commands[index].response = result
              state.commands[index].completedAt = Date()
            }
            state.lastCommand = Date()
            await publish()
          } else {
            result =
              DesktopFailure(
                "command_timeout", "Host stopped before dispatch; no action was started"
              ).response
          }
          try await complete(id: command.id, connection: connection, result: result)
        case .idle:
          commandRecoveryAttempt = 0
          // No await between checking the sticky flag and retiring this task:
          // a later actor callback observes nil and starts the next drain.
          if !pendingRefresh { return }
        }
        guard running, acceptingCommands, generation == current else { return }
        commandRecoveryAttempt = 0
      } catch is CancellationError { return } catch {
        guard running, acceptingCommands, generation == current else {
          state.errors.insert(error.localizedDescription, at: 0)
          state.errors = Array(state.errors.prefix(50))
          await publish()
          return
        }
        if await rejectAuthentication(error) { return }
        commandRecoveryAttempt += 1
        await recover(error, attempt: commandRecoveryAttempt, source: .commands)
        pendingRefresh = true
        let wait = delay(commandRecoveryAttempt)
        commandRetryTask = Task {
          do { try await Task.sleep(for: .seconds(wait)) } catch { return }
          guard !Task.isCancelled, self.running, self.acceptingCommands, self.generation == current
          else { return }
          self.commandRetryTask = nil
          self.requestCommandRefresh(generation: current, connection: connection)
        }
        return
      }
    }
  }
  private func complete(id: String, connection: Connection, result: JSONValue) async throws {
    let deadline = ContinuousClock.now.advanced(by: .seconds(5))
    var lastError: Error = DesktopFailure(
      "network_error", "Command completion could not be reported")
    for attempt in 0..<2 {
      let remaining = ContinuousClock.now.duration(to: deadline).seconds
      guard remaining > 0 else { break }
      do {
        let response = try await api.authenticatedRequest(
          connection.complete(commandId: id), body: connection.body(result),
          timeout: remaining, tokenProvider: tokenProvider)
        if (200..<300).contains(response.status) { return }
        if response.status == 409,
          (try? response.decode(ApiError.self))?.error.code == ApiConstants.apiErrorCodeConflict
        {
          return
        }
        if await rejectAuthority(response) {
          throw DesktopFailure(
            "result_unconfirmed",
            "Command may have executed, but its result could not be confirmed by the server")
        }
        lastError = DesktopFailure("network_error", "Completion failed (HTTP \(response.status))")
      } catch {
        if await rejectAuthentication(error) {
          throw DesktopFailure(
            "result_unconfirmed",
            "Command may have executed, but its result could not be confirmed by the server")
        }
        lastError = error
      }
      if attempt == 0 && ContinuousClock.now.duration(to: deadline).seconds > 2 {
        try await Task.sleep(for: .seconds(2))
      }
    }
    throw lastError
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
        await loopbackServer.updateWorkspaces(mapping)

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
    guard let connection, running, acceptingCommands else { return }
    requestAccessSync(generation: generation, connection: connection)
  }

  public func updateAccess(_ option: RemoteDeviceAccessOption) async throws
    -> RemoteDeviceAccessState
  {
    guard let connection, running, acceptingCommands else {
      throw DesktopFailure("offline", "Go online before changing remote access")
    }
    let current = generation
    let deviceId: String
    if let existingId = state.accessState?.deviceId {
      deviceId = existingId
    } else if let fetched = await fetchAccessState(generation: current, connection: connection) {
      deviceId = fetched.deviceId
    } else {
      throw DesktopFailure("missing_device", "Unable to locate this Mac in remote devices")
    }
    let provider = tokenProvider
    let response = try await api.authenticatedRequest(
      ApiRoutes.remoteDeviceSetAccess(deviceId: deviceId),
      body: option.requestBody(now: Date()),
      timeout: 10,
      tokenProvider: { forceRefresh in
        let token = try await provider(forceRefresh)
        try await self.checkGeneration(current)
        return token
      }
    )
    try checkGeneration(current)
    guard (200..<300).contains(response.status) else {
      let message =
        (try? response.decode(ApiError.self))?.error.message
        ?? "Unable to update remote access (HTTP \(response.status))"
      throw DesktopFailure("network_error", message)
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

  private func synchronizeAccessState(generation current: Int, connection: Connection) async {
    defer { if generation == current { accessSyncTask = nil } }
    while running && acceptingCommands && generation == current {
      pendingAccessSync = false
      if let fetched = await fetchAccessState(generation: current, connection: connection),
        running, acceptingCommands, generation == current, state.accessState != fetched
      {
        state.accessState = fetched
        await publish()
      }
      if !pendingAccessSync { return }
    }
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

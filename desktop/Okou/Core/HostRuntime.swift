import CoreServices
import Foundation
import os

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
  public var lastHeartbeat: Date?
  public var usesPresence = false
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
  private static let logger = Logger(subsystem: "ai.okou.desktop", category: "host-runtime")
  private let api: APIClient
  private let executor: CommandExecutor
  private let notifications: any CommandNotifications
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
    let usesPresence: Bool
    let channelName: String
    init?(registration: ComputerUseHostRegistration) {
      guard UUID(uuidString: registration.hostId) != nil, registration.connectionGeneration > 0
      else { return nil }
      rendezvous = registration.rendezvous == true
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
  private var workspaceSyncTask: Task<Void, Never>?
  private var pendingWorkspaceSync = false
  private var accessSyncTask: Task<Bool, Never>?
  private var pendingAccessSync = false
  private var skillWatcher: SkillDirectoryWatcher?
  private var watchedSkillPaths: [String] = []
  private enum RecoverySource: Equatable {
    case registration, heartbeat, state, notifications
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
    requestUpdate: (@MainActor @Sendable () -> Void)? = nil,
    tokenProvider: @escaping @Sendable (Bool) async throws -> String,
    onChange: @escaping @MainActor @Sendable (RuntimeState) -> Void
  ) {
    self.api = api
    self.executor = executor
    self.notifications = notifications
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
    guard let connection, connection.usesPresence, running, acceptingCommands else { return }
    let current = generation
    if advertisedFingerprint(await body(refreshIrohProof: false)) != lastAdvertisedState {
      requestStateRefresh(generation: current, connection: connection)
    }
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
    var capabilities = await executor.supportedCapabilities()
    if requestUpdate != nil { capabilities.append("node.update.v1") }
    // Pin the selected transport across child restarts until the next registration.
    if connection?.rendezvous == true { capabilities.append("node.rendezvous.v1") }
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
  private static func replacingIrohTransport(
    _ payload: JSONValue, with transport: JSONValue?
  ) -> JSONValue {
    guard case .object(var fields) = payload else { return payload }
    if let transport {
      fields["irohTransport"] = transport
    } else {
      fields.removeValue(forKey: "irohTransport")
    }
    return .object(fields)
  }
  private static func withoutIrohTransport(_ payload: JSONValue) -> JSONValue {
    replacingIrohTransport(payload, with: nil)
  }
  private func recordIrohTransportDegradation(_ context: String, response: APIResponse) {
    let detail =
      (try? response.decode(ApiError.self))?.error.message ?? "Invalid iroh transport proof"
    Self.logger.warning(
      "Tunnel v3 proof rejected during \(context, privacy: .public); continuing online without irohTransport: \(detail, privacy: .public)"
    )
    state.errors.insert(
      "\(ISO8601DateFormatter().string(from: Date())) Tunnel v3 proof rejected (\(context)); continuing without irohTransport: \(detail)",
      at: 0)
    state.errors = Array(state.errors.prefix(50))
  }
  private enum IrohRecoveryTarget {
    case registration
    case state(Connection, APIRequestTrace)
    case heartbeat(Connection, APIRequestTrace)

    var label: String {
      switch self {
      case .registration: "registration"
      case .state: "state"
      case .heartbeat: "heartbeat"
      }
    }
  }
  private func sendForIrohRecovery(
    _ target: IrohRecoveryTarget, payload: JSONValue, generation current: Int
  ) async throws -> APIResponse {
    try checkGeneration(current)
    switch target {
    case .registration:
      return try await api.authenticatedRequest(
        ApiRoutes.computerUseHostRegister, body: payload, timeout: 10,
        tokenProvider: tokenProvider)
    case .state(let connection, let trace):
      return try await request(
        connection.state, connection: connection, body: payload, timeout: 10,
        generation: current, trace: trace)
    case .heartbeat(let connection, let trace):
      return try await request(
        connection.heartbeat, connection: connection, body: payload, timeout: 10,
        generation: current, trace: trace)
    }
  }
  /// Handles `403 INVALID_IROH_TRANSPORT` without taking the host offline:
  /// requests one freshly signed proof and retries once; if still rejected,
  /// logs the degradation and retries without `irohTransport` so V2 stays
  /// online while V3 clients fail closed with 503.
  private func executeWithIrohProofRecovery(
    _ target: IrohRecoveryTarget, payload: JSONValue, generation current: Int
  ) async throws -> APIResponse {
    let first = try await sendForIrohRecovery(target, payload: payload, generation: current)
    guard Self.isInvalidIrohTransport(first), payload["irohTransport"] != .null else {
      return first
    }
    var latest = first
    if let refreshed = await executor.node.freshIrohTransport() {
      let retryPayload = Self.replacingIrohTransport(payload, with: refreshed)
      latest = try await sendForIrohRecovery(target, payload: retryPayload, generation: current)
      guard Self.isInvalidIrohTransport(latest) else {
        return latest
      }
    }
    recordIrohTransportDegradation(target.label, response: latest)
    return try await sendForIrohRecovery(
      target, payload: Self.withoutIrohTransport(payload), generation: current)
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
    recoveries.removeAll()
    state.status = "connecting"
    state.lastError = nil
    state.updateRequired = false
    state.minimumSupportedVersion = nil
    await executor.node.setReadinessObserver { [weak self] in
      await self?.refreshAdvertisement()
    }
    await executor.node.setOfferRelease { [notifications] name in
      await notifications.releaseOffer(name)
    }
    await executor.node.setInstallationId(installationId)
    await executor.node.updatePermissions(permissions)
    await executor.node.start()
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
    // Old APIs drop the opt-in field. Retire the Ably branch when older
    // Desktop builds and helper versions are excluded and API rollback closes.
    if await executor.node.supportsRendezvous {
      registrationBody["rendezvous"] = .bool(true)
    }
    let response = try await executeWithIrohProofRecovery(
      .registration, payload: registrationBody, generation: current)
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
        recordIrohTransportDegradation("registration", response: response)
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
    if let relays = registration.irohRelays, !relays.isEmpty {
      await executor.node.setIrohRelays(relays)
    }
    lastAdvertisedState = advertisedFingerprint(advertised)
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
      if connection.rendezvous {
        await self.nodeLoop(generation: current, connection: connection)
        return
      }
      await self.notificationLoop(
        subscription: subscription, generation: current, connection: connection)
    }
    requestWorkspaceSync(generation: current, connection: connection)
    requestAccessSync(generation: current, connection: connection)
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
    await executor.node.stop()
    await publish()
    await stopNotifications()
    if connection == nil {
      running = false
      generation += 1
    }
    // A delayed registration owns its late-connection cleanup. Wait for that
    // request before allowing application termination to discard its result.
    _ = try? await registrationTask?.task.value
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
        let response = try await executeWithIrohProofRecovery(
          .state(connection, trace), payload: advertised, generation: current)
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else {
          throw DesktopFailure("network_error", "Host state synchronization failed (HTTP \(response.status))")
        }
        _ = try response.decode(ComputerUseHostHeartbeat.self)
        stateDiagnostics.finish(outcome: .recovered, requests: operation.requests, operation: operation)
        await notifications.setAvailable(true, channelName: connection.channelName)
        guard running, generation == current else { return }
        lastAdvertisedState = advertisedFingerprint(advertised)
        state.lastHeartbeat = Date()
        clearRecovery(.state)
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
        let response = try await executeWithIrohProofRecovery(
          .heartbeat(connection, trace), payload: await body(), generation: current)
        let operation = await trace.snapshot()
        guard running, generation == current else { return }
        if await rejectAuthority(response) { return }
        guard (200..<300).contains(response.status) else {
          throw DesktopFailure("network_error", "Heartbeat failed (HTTP \(response.status))")
        }
        _ = try response.decode(ComputerUseHostHeartbeat.self)
        heartbeatDiagnostics.finish(
          outcome: .recovered, requests: operation.requests, operation: operation)
        state.lastHeartbeat = Date()
        clearRecovery(.heartbeat)
        attempt = 0
        wait = 15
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
    if Self.isInvalidIrohTransport(response) {
      recordIrohTransportDegradation("authority", response: response)
      return false
    }
    heartbeatDiagnostics.finish(outcome: .authorityRejected, terminalStatus: response.status)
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
    notificationTask?.cancel()
    let task = notificationTask
    notificationTask = nil
    notificationReady = false
    // The Rust child owns the control socket and can admit wakes independently.
    if connection?.rendezvous == true { await executor.node.stop() }
    await notifications.stop()
    await task?.value
    let reports = Array(notificationReports.values)
    notificationReports.removeAll()
    for report in reports { report.cancel() }
    for report in reports { await report.value }
  }
  private func nodeLoop(generation current: Int, connection: Connection) async {
    var attempt = 0
    while running, acceptingCommands, generation == current, !Task.isCancelled {
      do {
        let response = try await request(
          ApiRoutes.computerUseHostRendezvous(hostId: connection.hostId), connection: connection,
          body: .object([:]), timeout: 10, generation: current)
        try checkGeneration(current)
        guard acceptingCommands, !Task.isCancelled else { return }
        guard response.status == 200, let events = await executor.node.rendezvous(response.body) else {
          throw DesktopFailure("network_error", "Node rendezvous unavailable")
        }
        for await event in events {
          guard running, acceptingCommands, generation == current, !Task.isCancelled else { return }
          switch event {
          case "ready":
            attempt = 0
            notificationReady = true
            clearRecovery(.notifications)
            requestStateRefresh(generation: current, connection: connection)
            requestWorkspaceSync(generation: current, connection: connection)
            requestAccessSync(generation: current, connection: connection)
            await publish()
          case ApiConstants.computerUseUpdateRequestedEvent:
            await requestUpdate?()
          case "accessChanged":
            requestAccessSync(generation: current, connection: connection)
          case "workspacesChanged":
            requestWorkspaceSync(generation: current, connection: connection)
          default: break
          }
        }
      } catch is CancellationError { return }
      catch {
        guard running, acceptingCommands, generation == current else { return }
        requestStateRefresh(generation: current, connection: connection)
      }
      guard running, acceptingCommands, generation == current, !Task.isCancelled else { return }
      notificationReady = false
      attempt += 1
      await recover(DesktopFailure("network_error", "Node rendezvous disconnected"),
        attempt: attempt, source: .notifications)
      do { try await Task.sleep(for: .seconds(delay(attempt))) } catch { return }
    }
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
          requestWorkspaceSync(generation: current, connection: connection)
          requestAccessSync(generation: current, connection: connection)
          scheduleNotificationReport("ready", connection: connection)
        case .pipeWake(let payload):
          // Order the stdin writes. The node runs each accepted wake concurrently.
          await executor.handlePipeWake(payload)
        case .rtcSignal(let pipeId, let data):
          await executor.node.forwardRtcSignal(pipeId: pipeId, data: data)
        case .updateRequested:
          await requestUpdate?()
        case .accessChanged:
          requestAccessSync(generation: current, connection: connection)
        case .agentAccessRevoked:
          await executor.node.revokeAgentAccess()
          requestAccessSync(generation: current, connection: connection)
        case .accessRevoked:
          await executor.terminateActivePipes()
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
    guard let connection, running, acceptingCommands else { return }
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

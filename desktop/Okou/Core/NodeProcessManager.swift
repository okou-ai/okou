import Darwin
import Foundation

/// NDJSON control messages Desktop writes to `okou-node desktop` stdin.
///
/// `pipeWake` payloads carry credentials and MUST NOT be
/// written to logs, crash breadcrumbs, or command arguments.
public enum NodeControlMessage: Sendable, Equatable {
  case configure(
    hostId: String?, workspaces: [String: String], permissions: JSONValue, nativeScreen: Bool = false,
    installationId: String? = nil, irohRelays: [String] = [])
  case refreshIrohTransport
  case rendezvous(JSONValue)
  case pipeWake(JSONValue)
  case rtcSignal(String, JSONValue)
  case prepareUpdate
  case agentAccessRevoked
  case accessRevoked
  case goaway(reason: String)

  public var line: Data {
    let value: JSONValue
    switch self {
    case .configure(
      let hostId, let workspaces, let permissions, let nativeScreen, let installationId,
      let irohRelays):
      var fields: [String: JSONValue] = [
        "type": .string("configure"),
        "hostId": hostId.map(JSONValue.string) ?? .null,
        "workspaces": .array(
          workspaces.keys.sorted().map { id in
            JSONValue.object(["id": .string(id), "path": .string(workspaces[id] ?? "")])
          }),
        "nativeScreen": .bool(nativeScreen),
        "permissions": .object([
          "accessibility": .bool(permissions["accessibility"].bool ?? false),
          "screenRecording": .bool(permissions["screenRecording"].bool ?? false),
        ]),
      ]
      if let installationId, !installationId.isEmpty {
        fields["installationId"] = .string(installationId)
      }
      if !irohRelays.isEmpty {
        fields["irohRelays"] = .strings(irohRelays)
      }
      value = .object(fields)
    case .refreshIrohTransport:
      value = .object(["type": .string("refreshIrohTransport")])
    case .rtcSignal(let pipeId, let data):
      value = .object(["type": .string("rtcSignal"), "pipeId": .string(pipeId), "data": data])
    case .rendezvous(let credentials):
      value = .object(["type": .string("rendezvous"), "credentials": credentials])
    case .pipeWake(let payload):
      value = .object(["type": .string("pipeWake"), "payload": payload])
    case .prepareUpdate:
      value = .object(["type": .string("prepareUpdate")])
    case .agentAccessRevoked:
      value = .object(["type": .string("agentAccessRevoked")])
    case .accessRevoked:
      value = .object(["type": .string("accessRevoked")])
    case .goaway(let reason):
      value = .object(["type": .string("goaway"), "reason": .string(reason)])
    }
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
    var data = (try? encoder.encode(value)) ?? Data()
    data.append(0x0A)
    return data
  }

  public static func isReady(_ line: Data) -> Bool {
    guard let value = try? JSONDecoder().decode(JSONValue.self, from: line),
      value["type"].string == "ready",
      let minimum = value["protocol"]["min"].number,
      let maximum = value["protocol"]["max"].number,
      minimum <= 2, maximum >= 2
    else { return false }
    return true
  }
}

/// Exponential restart delay for a node that exits unexpectedly.
public struct NodeRestartPolicy: Sendable, Equatable {
  public var initialDelay: Duration
  public var maximumDelay: Duration
  /// A node that stayed up this long restarts from `initialDelay` again.
  public var stableUptime: Duration

  public init(
    initialDelay: Duration = .milliseconds(500),
    maximumDelay: Duration = .seconds(30),
    stableUptime: Duration = .seconds(60)
  ) {
    self.initialDelay = initialDelay
    self.maximumDelay = maximumDelay
    self.stableUptime = stableUptime
  }

  public func delay(attempt: Int) -> Duration {
    let doublings = max(0, min(attempt - 1, 16))
    let delay = initialDelay * (1 << doublings)
    return delay < maximumDelay ? delay : maximumDelay
  }
}

public protocol NodeProcessHandle: Sendable {
  func write(_ data: Data) throws
  /// Closes stdin; the node drains its sessions and exits on EOF.
  func closeInput()
  func terminate()
}

public typealias NodeLauncher =
  @Sendable (
    _ onOutputLine: @escaping @Sendable (Data) -> Void,
    _ onExit: @escaping @Sendable () -> Void
  ) throws -> any NodeProcessHandle

/// Supervises the resident `okou-node desktop` child process.
///
/// Okou.app launches the node directly, so macOS attributes the node's Screen
/// Recording and Accessibility use to Okou.app. The node serves the
/// tunnel and services, and runs every Ably `pipeWake` in-process. If Desktop
/// crashes, the node exits on stdin EOF.
public actor NodeProcessManager {
  public static let nodeTunnelCapability = "node.tunnel.v2"
  public static let nodeTunnelV3Capability = "node.tunnel.v3"
  private static let readyPollInterval: Duration = .milliseconds(100)
  private static let readyTimeout: Duration = .seconds(5)
  /// The node drains for about 3.5 s after stdin EOF so exec children can exit.
  private static let stopTimeout: Duration = .seconds(5)
  private static let irohProofHardLimitSeconds: Double = 240

  public let isAvailable: Bool
  private let launcher: NodeLauncher?
  private let restartPolicy: NodeRestartPolicy
  private var updateWaiter: CheckedContinuation<Bool, Never>?
  private var irohRefreshWaiters: [UUID: CheckedContinuation<JSONValue?, Never>] = [:]
  private var wanted = false
  private var process: (any NodeProcessHandle)?
  private var processGeneration = 0
  private var launchedAt: ContinuousClock.Instant?
  private var restartAttempt = 0
  private var restartTask: Task<Void, Never>?
  public private(set) var isReady = false
  private var nodeEvents: AsyncStream<String>.Continuation?
  public private(set) var supportsRendezvous = false
  public private(set) var supportsTrickle = false
  public private(set) var supportsTunnelV3 = false
  public private(set) var irohTransport: JSONValue?
  private var hostId: String?
  private var installationId: String?
  private var irohRelays: [String] = []
  private var workspaces: [String: String] = [:]
  private var permissions: JSONValue = .object([
    "accessibility": .bool(false), "screenRecording": .bool(false),
  ])
  private var offerRelease: (@Sendable (String) async -> Void)?
  private var readinessObserver: (@Sendable () async -> Void)?

  private static func tunnelV3EnvEnabled() -> Bool {
    guard let raw = ProcessInfo.processInfo.environment["OKOU_TUNNEL_V3"]?
      .trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    else { return false }
    return raw == "1" || raw == "true"
  }

  public init(
    helpersDirectory: URL? = nil,
    apiURL: URL? = nil,
    appVersion: String = "",
    home: URL = FileManager.default.homeDirectoryForCurrentUser,
    launcher: NodeLauncher? = nil,
    restartPolicy: NodeRestartPolicy = NodeRestartPolicy()
  ) {
    self.restartPolicy = restartPolicy
    if let launcher {
      self.isAvailable = true
      self.launcher = launcher
      return
    }
    if let helpersDirectory, let apiURL {
      let executableURL = helpersDirectory.appendingPathComponent("okou-node")
      if FileManager.default.isExecutableFile(atPath: executableURL.path) {
        self.isAvailable = true
        var arguments = [
          "desktop", "--api-url", apiURL.absoluteString, "--app-version", appVersion,
        ]
        if Self.tunnelV3EnvEnabled() {
          arguments.append("--enable-tunnel-v3")
        }
        self.launcher = Self.makeProcessLauncher(
          executableURL: executableURL,
          arguments: arguments,
          helpersDirectory: helpersDirectory,
          home: home
        )
        return
      }
    }
    self.isAvailable = false
    self.launcher = nil
  }

  /// Launches the node (once) and waits briefly for protocol readiness.
  @discardableResult
  public func start() async -> Bool {
    guard isAvailable else { return false }
    if !wanted {
      wanted = true
      restartAttempt = 0
      launch()
    }
    var waited: Duration = .zero
    while wanted, !isReady, waited < Self.readyTimeout {
      try? await Task.sleep(for: Self.readyPollInterval)
      waited += Self.readyPollInterval
    }
    return isReady
  }

  /// The bundled node keeps serving until it can atomically close admission.
  public func waitForUpdateWindow() async -> Bool {
    guard wanted, process != nil else { return true }
    guard updateWaiter == nil, send(.prepareUpdate) else { return false }
    return await withCheckedContinuation { updateWaiter = $0 }
  }

  private func finishUpdateWait(ready: Bool) {
    updateWaiter?.resume(returning: ready)
    updateWaiter = nil
  }

  /// Strips ephemeral proof signature fields (`proofTimestamp`, `endpointProof`) so
  /// periodic proof refreshes do not trigger spurious `/state` re-advertisements.
  public static func irohTransportStructuralDescriptor(_ value: JSONValue?) -> JSONValue? {
    guard case .object(var fields) = value else { return value }
    fields.removeValue(forKey: "proofTimestamp")
    fields.removeValue(forKey: "endpointProof")
    return .object(fields)
  }

  private static func isProofFresh(
    _ transport: JSONValue, maxAgeSeconds: Double, now: TimeInterval
  ) -> Bool {
    guard let ts = transport["proofTimestamp"].number else { return false }
    return abs(now - ts) <= maxAgeSeconds
  }

  private func resumeIrohRefreshWaiters(_ value: JSONValue?) {
    guard !irohRefreshWaiters.isEmpty else { return }
    let waiters = irohRefreshWaiters.values
    irohRefreshWaiters.removeAll()
    for waiter in waiters {
      waiter.resume(returning: value)
    }
  }

  private func timeoutIrohRefreshWaiter(_ id: UUID) {
    guard let waiter = irohRefreshWaiters.removeValue(forKey: id) else { return }
    waiter.resume(returning: nil)
  }

  /// Returns an `irohTransport` descriptor whose `proofTimestamp` is fresh enough for
  /// the API's 300 s clock-skew window. If the cached proof is stale (e.g. after macOS
  /// sleep/wake), sends `refreshIrohTransport` on stdin and awaits a newly signed proof.
  /// Never returns an expired proof (> 240 s old) that would trigger HTTP 403 shutdown.
  public func freshIrohTransport(
    maxAgeSeconds: Double = 120,
    timeout: Duration = .seconds(2)
  ) async -> JSONValue? {
    guard let cached = irohTransport else { return nil }
    let now = Date().timeIntervalSince1970
    if Self.isProofFresh(cached, maxAgeSeconds: maxAgeSeconds, now: now) {
      return cached
    }
    guard wanted, isReady, send(.refreshIrohTransport) else {
      return Self.isProofFresh(cached, maxAgeSeconds: Self.irohProofHardLimitSeconds, now: now)
        ? cached : nil
    }
    let id = UUID()
    let timeoutTask = Task { [weak self] in
      try? await Task.sleep(for: timeout)
      guard !Task.isCancelled else { return }
      await self?.timeoutIrohRefreshWaiter(id)
    }
    let refreshed: JSONValue? = await withCheckedContinuation { continuation in
      irohRefreshWaiters[id] = continuation
    }
    timeoutTask.cancel()
    let postNow = Date().timeIntervalSince1970
    if let refreshed,
      Self.isProofFresh(refreshed, maxAgeSeconds: Self.irohProofHardLimitSeconds, now: postNow)
    {
      return refreshed
    }
    if let latest = irohTransport,
      Self.isProofFresh(latest, maxAgeSeconds: Self.irohProofHardLimitSeconds, now: postNow)
    {
      return latest
    }
    return nil
  }

  /// Sends GOAWAY, closes stdin, and waits for the node to drain and exit.
  public func stop() async {
    finishUpdateWait(ready: false)
    resumeIrohRefreshWaiters(nil)
    wanted = false
    restartTask?.cancel()
    restartTask = nil
    isReady = false
    supportsRendezvous = false
    supportsTunnelV3 = false
    irohTransport = nil
    irohRelays = []
    nodeEvents?.finish()
    nodeEvents = nil
    hostId = nil
    guard let running = process else { return }
    let generation = processGeneration
    _ = send(.goaway(reason: "shutdown"))
    running.closeInput()
    var waited: Duration = .zero
    while process != nil, processGeneration == generation, waited < Self.stopTimeout {
      try? await Task.sleep(for: Self.readyPollInterval)
      waited += Self.readyPollInterval
    }
    if processGeneration == generation, let stuck = process {
      stuck.terminate()
      process = nil
    }
  }

  public func setOfferRelease(_ release: @escaping @Sendable (String) async -> Void) {
    offerRelease = release
  }

  public func setReadinessObserver(_ observer: @escaping @Sendable () async -> Void) {
    readinessObserver = observer
  }

  public var nativeScreenEnabled: Bool {
    hostId != nil && permissions["accessibility"].bool == true
      && permissions["screenRecording"].bool == true
  }

  public func setHostId(_ id: String?) {
    guard hostId != id else { return }
    hostId = id
    sendConfiguration()
  }

  public func setInstallationId(_ id: String?) {
    guard installationId != id else { return }
    installationId = id
    sendConfiguration()
  }

  public func setIrohRelays(_ relays: [String]) {
    guard irohRelays != relays else { return }
    irohRelays = relays
    sendConfiguration()
  }

  public func updateWorkspaces(_ mapping: [String: String]) {
    guard workspaces != mapping else { return }
    workspaces = mapping
    sendConfiguration()
  }

  public func updatePermissions(_ value: JSONValue) {
    guard permissions != value else { return }
    permissions = value
    sendConfiguration()
  }

  func rendezvous(_ credentials: JSONValue) -> AsyncStream<String>? {
    guard isReady, supportsRendezvous, send(.rendezvous(credentials)) else { return nil }
    let stream = AsyncStream<String>.makeStream()
    nodeEvents?.finish()
    nodeEvents = stream.continuation
    return stream.stream
  }

  public func forwardRtcSignal(pipeId: String, data: JSONValue) {
    guard isReady, supportsTrickle else { return }
    _ = send(.rtcSignal(pipeId, data))
  }

  /// Forwards an Ably `pipeWake` payload; the node validates it and runs the pipe.
  @discardableResult
  public func forwardPipeWake(_ payload: JSONValue) -> Bool {
    guard isReady else { return false }
    return send(.pipeWake(payload))
  }

  public func revokeAgentAccess() {
    _ = send(.agentAccessRevoked)
  }

  /// Closes every tunnel session and pipe in the node.
  public func revokeAccess() {
    _ = send(.accessRevoked)
  }

  private func launch() {
    guard wanted, process == nil, let launcher else { return }
    processGeneration += 1
    let generation = processGeneration
    do {
      process = try launcher(
        { [weak self] line in
          Task { await self?.handleOutput(line, generation: generation) }
        },
        { [weak self] in
          Task { await self?.handleExit(generation: generation) }
        })
      launchedAt = .now
      sendConfiguration()
    } catch {
      process = nil
      scheduleRestart()
    }
  }

  private func handleOutput(_ line: Data, generation: Int) {
    guard generation == processGeneration, wanted else { return }
    guard let value = try? JSONDecoder().decode(JSONValue.self, from: line) else { return }
    if value["type"].string == "rendezvous", let event = value["event"].string {
      if event == "disconnected" {
        nodeEvents?.finish()
        nodeEvents = nil
      } else {
        nodeEvents?.yield(event)
      }
      return
    }
    if value["type"].string == "rtcDone", let channel = value["channel"].string, let offerRelease {
      Task { await offerRelease(channel) }
      return
    }
    if value["type"].string == "irohTransport" {
      let transport = value["irohTransport"]
      if transport != .null {
        let previousStructural = Self.irohTransportStructuralDescriptor(irohTransport)
        let nextStructural = Self.irohTransportStructuralDescriptor(transport)
        irohTransport = transport
        resumeIrohRefreshWaiters(transport)
        if previousStructural != nextStructural {
          notifyReadinessObserver()
        }
      }
      return
    }
    if updateWaiter != nil, value["type"].string == "updateReady" {
      finishUpdateWait(ready: true)
      return
    }
    guard !isReady, NodeControlMessage.isReady(line) else { return }
    supportsRendezvous = value["rendezvous"].bool == true
    supportsTrickle = value["trickle"].bool == true
    supportsTunnelV3 = value["tunnelV3"].bool == true
    isReady = true
    notifyReadinessObserver()
  }

  private func handleExit(generation: Int) {
    guard generation == processGeneration, process != nil else { return }
    finishUpdateWait(ready: false)
    resumeIrohRefreshWaiters(nil)
    process = nil
    nodeEvents?.finish()
    nodeEvents = nil
    let wasReady = isReady
    isReady = false
    supportsRendezvous = false
    supportsTunnelV3 = false
    irohTransport = nil
    if wasReady { notifyReadinessObserver() }
    if wanted { scheduleRestart() }
  }

  private func scheduleRestart() {
    guard wanted, restartTask == nil else { return }
    if let launchedAt, ContinuousClock.now - launchedAt >= restartPolicy.stableUptime {
      restartAttempt = 0
    }
    restartAttempt += 1
    let delay = restartPolicy.delay(attempt: restartAttempt)
    restartTask = Task { [weak self] in
      try? await Task.sleep(for: delay)
      guard !Task.isCancelled else { return }
      await self?.relaunchAfterBackoff()
    }
  }

  private func relaunchAfterBackoff() {
    restartTask = nil
    launch()
  }

  private func sendConfiguration() {
    _ = send(
      .configure(
        hostId: hostId, workspaces: workspaces, permissions: permissions,
        nativeScreen: nativeScreenEnabled, installationId: installationId,
        irohRelays: irohRelays))
  }

  private func send(_ message: NodeControlMessage) -> Bool {
    guard let process else { return false }
    do {
      try process.write(message.line)
      return true
    } catch {
      return false
    }
  }

  private func notifyReadinessObserver() {
    guard let observer = readinessObserver else { return }
    Task { await observer() }
  }

  private static func makeProcessLauncher(
    executableURL: URL,
    arguments: [String],
    helpersDirectory: URL,
    home: URL
  ) -> NodeLauncher {
    return { onOutputLine, onExit in
      let process = Process()
      process.executableURL = executableURL
      process.arguments = arguments
      process.currentDirectoryURL = home
      process.environment = Self.buildEnvironment(helpersDirectory: helpersDirectory, home: home)

      let stdinPipe = Pipe()
      let stdoutPipe = Pipe()
      process.standardInput = stdinPipe
      process.standardOutput = stdoutPipe
      process.standardError = FileHandle.nullDevice
      // Writing after the node exits must fail with EPIPE instead of killing Desktop.
      _ = fcntl(stdinPipe.fileHandleForWriting.fileDescriptor, F_SETNOSIGPIPE, 1)

      let lines = LineBuffer(onLine: onOutputLine)
      stdoutPipe.fileHandleForReading.readabilityHandler = { handle in
        let chunk = handle.availableData
        if chunk.isEmpty {
          handle.readabilityHandler = nil
          return
        }
        lines.append(chunk)
      }
      // The readability handler detaches itself at stdout EOF.
      process.terminationHandler = { _ in
        onExit()
      }

      do {
        try process.run()
      } catch {
        stdoutPipe.fileHandleForReading.readabilityHandler = nil
        throw error
      }
      return ManagedNodeProcess(process: process, input: stdinPipe.fileHandleForWriting)
    }
  }

  static func buildEnvironment(helpersDirectory: URL, home: URL) -> [String: String] {
    var env = ProcessInfo.processInfo.environment
    env["HOME"] = home.path
    env["USER"] = NSUserName()
    env["LOGNAME"] = NSUserName()
    env["SHELL"] = "/bin/zsh"
    env["LANG"] = env["LANG"] ?? "en_US.UTF-8"
    env["OKOU_HELPERS_DIR"] = helpersDirectory.path
    let basePath = "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
    if let existing = env["PATH"], !existing.isEmpty {
      env["PATH"] = "\(helpersDirectory.path):\(existing):\(basePath)"
    } else {
      env["PATH"] = "\(helpersDirectory.path):\(basePath)"
    }
    return env
  }
}

/// Splits stdout chunks into newline-terminated lines.
final class LineBuffer: @unchecked Sendable {
  private static let maxLineBytes = 64 * 1024
  private let lock = NSLock()
  private var buffer = Data()
  private let onLine: @Sendable (Data) -> Void

  init(onLine: @escaping @Sendable (Data) -> Void) {
    self.onLine = onLine
  }

  func append(_ chunk: Data) {
    let lines: [Data] = lock.withLock {
      buffer.append(chunk)
      var complete: [Data] = []
      while let newline = buffer.firstIndex(of: 0x0A) {
        complete.append(Data(buffer[buffer.startIndex..<newline]))
        buffer.removeSubrange(buffer.startIndex...newline)
      }
      if buffer.count > Self.maxLineBytes {
        buffer.removeAll()
      }
      return complete
    }
    for line in lines { onLine(line) }
  }
}

private final class ManagedNodeProcess: NodeProcessHandle, @unchecked Sendable {
  private let lock = NSLock()
  private let process: Process
  private let input: FileHandle
  private var inputClosed = false

  init(process: Process, input: FileHandle) {
    self.process = process
    self.input = input
  }

  func write(_ data: Data) throws {
    try lock.withLock {
      guard !inputClosed else {
        throw DesktopFailure("node_unavailable", "The node input is closed")
      }
      try input.write(contentsOf: data)
    }
  }

  func closeInput() {
    lock.withLock {
      guard !inputClosed else { return }
      inputClosed = true
      try? input.close()
    }
  }

  func terminate() {
    closeInput()
    lock.withLock {
      if process.isRunning {
        process.terminate()
      }
    }
  }
}

import Darwin
import Foundation

/// NDJSON control messages Desktop writes to `okou-node desktop` stdin.
///
/// V3 response messages carry credentials and MUST NOT be
/// written to logs, crash breadcrumbs, or command arguments.
public enum NodeControlMessage: Sendable, Equatable {
  case configure(
    hostId: String?, workspaces: [String: String], permissions: JSONValue,
    installationId: String? = nil, irohRelays: [String] = [], irohRelayToken: String? = nil)
  case refreshIrohTransport
  case refreshLocalAgentHooks
  case v3Presence(String)
  case v3Response(String, JSONValue)
  case chrome(String?)
  case chromeManage(profile: String, name: String?)
  case prepareUpdate
  case accessRevoked
  case goaway(reason: String)

  public var line: Data {
    let value: JSONValue
    switch self {
    case .configure(
      let hostId, let workspaces, let permissions, let installationId,
      let irohRelays, let irohRelayToken):
      var fields: [String: JSONValue] = [
        "type": .string("configure"),
        "hostId": hostId.map(JSONValue.string) ?? .null,
        "workspaces": .array(
          workspaces.keys.sorted().map { id in
            JSONValue.object(["id": .string(id), "path": .string(workspaces[id] ?? "")])
          }),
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
      if let irohRelayToken, !irohRelayToken.isEmpty {
        fields["irohRelayToken"] = .string(irohRelayToken)
      }
      value = .object(fields)
    case .refreshIrohTransport:
      value = .object(["type": .string("refreshIrohTransport")])
    case .refreshLocalAgentHooks:
      value = .object(["type": .string("refreshLocalAgentHooks")])
    case .v3Presence(let channel):
      value = .object(["type": .string("v3Presence"), "channel": .string(channel)])
    case .v3Response(let id, let body):
      value = .object(["type": .string("v3Response"), "id": .string(id), "body": body])
    case .chrome(let id):
      value = .object([
        "type": .string("chrome"), "extension": id.map(JSONValue.string) ?? .null,
      ])
    case .chromeManage(let profile, let name):
      value = .object([
        "type": .string("chromeManage"), "profile": .string(profile),
        "name": name.map(JSONValue.string) ?? .null,
      ])
    case .prepareUpdate:
      value = .object(["type": .string("prepareUpdate")])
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
      value["type"].string == "ready"
    else { return false }
    return value["tunnelV3Version"].number == 3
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

public struct ChromeProfile: Decodable, Sendable, Identifiable, Equatable {
  public let profileId: String
  public var id: String { profileId }
  public let name: String
  public let active: Int
  public let version: String
  public let compatible: Bool
}

private struct ChromeProfileEnvelope: Decodable {
  let profiles: [ChromeProfile]
}

public struct ChromeStatus: Sendable, Equatable {
  public var profiles: [ChromeProfile] = []
  public var notice: String?
}

public struct ChromeRegistration: Sendable {
  public let extensionID: String
  private let allowedOrigins: [String]
  private let manifest: URL
  private let helper: URL
  private let name: String

  public init?(extensionID: String, development: Bool, helper: URL, support: URL) {
    // The signed app embeds the unpacked extension. Only the production host
    // also accepts the independently signed Chrome Web Store item.
    let bundledID = development ? "hhgdkphkgelbkkpkmhipademihjdgfcd" : "poamihhgpdaecnbkadnjdbnnbbcjbjbc"
    guard extensionID == bundledID else { return nil }
    let ids = development ? [bundledID] : [bundledID, "bmognlenmkabmphpncckgpgihdapkief"]
    allowedOrigins = ids.map { "chrome-extension://\($0)/" }
    self.extensionID = extensionID
    self.helper = helper
    let host = development ? "ai.okou.chrome.dev" : "ai.okou.chrome"
    name = host
    manifest = support.appendingPathComponent("Google/Chrome/NativeMessagingHosts")
      .appendingPathComponent(host + ".json")
  }

  public func install() throws {
    let registration: [String: Any] = [
      "name": name, "type": "stdio", "description": "Okou Desktop",
      "path": helper.path, "allowed_origins": allowedOrigins,
    ]
    let data = try JSONSerialization.data(
      withJSONObject: registration, options: [.sortedKeys, .withoutEscapingSlashes])
    let files = FileManager.default
    guard files.isExecutableFile(atPath: helper.path) else {
      throw DesktopFailure("missing_helper", "Install the latest Okou Desktop to connect Chrome.")
    }
    if files.contents(atPath: manifest.path) == data { return }
    try files.createDirectory(at: manifest.deletingLastPathComponent(), withIntermediateDirectories: true)
    try data.write(to: manifest, options: .atomic)
  }
}

public enum LocalAgentHookStatus: String, Decodable, Sendable, Equatable {
  case ready
  case missing
  case outdated
  case untrusted
  case cliNotFound = "cli_not_found"
}

public struct LocalAgentHooksHealth: Decodable, Sendable, Equatable {
  public let claude: LocalAgentHookStatus
  public let codex: LocalAgentHookStatus
  public let antigravity: LocalAgentHookStatus

  public init(
    claude: LocalAgentHookStatus = .cliNotFound,
    codex: LocalAgentHookStatus = .cliNotFound,
    antigravity: LocalAgentHookStatus = .cliNotFound
  ) {
    self.claude = claude
    self.codex = codex
    self.antigravity = antigravity
  }

  public var detectedHarnesses: [(name: String, status: LocalAgentHookStatus)] {
    let all: [(String, LocalAgentHookStatus)] = [
      ("Claude Code", claude),
      ("Codex", codex),
      ("Antigravity", antigravity),
    ]
    return all.filter { $0.1 != .cliNotFound }
  }

  public var hasDetectedTools: Bool { !detectedHarnesses.isEmpty }

  public var allReady: Bool {
    hasDetectedTools && detectedHarnesses.allSatisfy { $0.status == .ready }
  }

  public var anyReady: Bool {
    detectedHarnesses.contains { $0.status == .ready }
  }

  public var needsUpdate: Bool {
    detectedHarnesses.contains { $0.status == .outdated }
  }

  public var detectedNames: [String] {
    detectedHarnesses.map(\.name)
  }

  public var pendingNames: [String] {
    detectedHarnesses.filter { $0.status != .ready }.map(\.name)
  }
}

public struct LocalAgentHooksInstallResult: Decodable, Sendable, Equatable {
  public let health: LocalAgentHooksHealth
  public let codexNeedsManualTrust: Bool

  public init(health: LocalAgentHooksHealth, codexNeedsManualTrust: Bool = false) {
    self.health = health
    self.codexNeedsManualTrust = codexNeedsManualTrust
  }
}

/// Runs the bundled `okou-node hooks <status|install|uninstall> --json` helper
/// so Desktop can inspect and toggle local coding agent integration without a terminal.
public struct LocalAgentHooksManager: Sendable {
  private let helper: URL
  private let helpersDirectory: URL
  private let home: URL

  public init(
    helpersDirectory: URL,
    home: URL = FileManager.default.homeDirectoryForCurrentUser
  ) {
    self.helpersDirectory = helpersDirectory
    self.helper = helpersDirectory.appendingPathComponent("okou-node")
    self.home = home
  }

  public func status() async throws -> LocalAgentHooksHealth {
    let data = try await run(arguments: ["hooks", "status", "--json"])
    return try JSONDecoder().decode(LocalAgentHooksHealth.self, from: data)
  }

  public func install() async throws -> LocalAgentHooksInstallResult {
    let data = try await run(arguments: ["hooks", "install", "--json"])
    return try JSONDecoder().decode(LocalAgentHooksInstallResult.self, from: data)
  }

  public func uninstall() async throws -> LocalAgentHooksHealth {
    let data = try await run(arguments: ["hooks", "uninstall", "--json"])
    return try JSONDecoder().decode(LocalAgentHooksHealth.self, from: data)
  }

  private func run(arguments: [String]) async throws -> Data {
    let helperURL = helper
    let helpersDir = helpersDirectory
    let homeURL = home
    return try await Task.detached(priority: .userInitiated) {
      guard FileManager.default.isExecutableFile(atPath: helperURL.path) else {
        throw DesktopFailure(
          "missing_helper", "Reinstall Okou Desktop to manage local coding agents.")
      }
      let process = Process()
      process.executableURL = helperURL
      process.arguments = arguments
      process.currentDirectoryURL = homeURL
      process.environment = NodeProcessManager.buildEnvironment(
        helpersDirectory: helpersDir, home: homeURL)
      let stdoutPipe = Pipe()
      let stderrPipe = Pipe()
      process.standardInput = FileHandle.nullDevice
      process.standardOutput = stdoutPipe
      process.standardError = stderrPipe
      try process.run()
      let stdout = stdoutPipe.fileHandleForReading.readDataToEndOfFile()
      let stderr = stderrPipe.fileHandleForReading.readDataToEndOfFile()
      process.waitUntilExit()
      guard process.terminationStatus == 0 else {
        let detail =
          String(data: stderr, encoding: .utf8)?
          .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        throw DesktopFailure(
          "hooks_failed",
          detail.isEmpty ? "Couldn’t update coding agent integration." : detail)
      }
      return stdout
    }.value
  }
}

/// Supervises the resident `okou-node desktop` child process.
///
/// Okou.app launches the node directly, so macOS attributes the node's Screen
/// Recording and Accessibility use to Okou.app. The node serves the
/// tunnel and services, and handles presence and revocation. If Desktop
/// crashes, the node exits on stdin EOF.
public actor NodeProcessManager {
  public static let capabilities = [
    "node.local-agent.v1",
    "node.resources.v1",
    "node.service.v1",
    "node.terminal.v1",
  ]
  public static let nodeTunnelV3Capability = "node.tunnel.v3"
  private static let readyTimeout: Duration = .seconds(5)
  /// The node drains for about 3.5 s after stdin EOF so exec children can exit.
  private static let stopTimeout: Duration = .seconds(5)

  public let isAvailable: Bool
  private let launcher: NodeLauncher?
  private let restartPolicy: NodeRestartPolicy
  private var readyWaiters: [UUID: CheckedContinuation<Bool, Never>] = [:]
  private var exitWaiters: [CheckedContinuation<Void, Never>] = []
  private var updateWaiter: CheckedContinuation<Bool, Never>?
  private var irohRefreshWaiters: [UUID: CheckedContinuation<JSONValue?, Never>] = [:]
  private var wanted = false
  private var process: (any NodeProcessHandle)?
  private var processGeneration = 0
  private var launchedAt: ContinuousClock.Instant?
  private var restartAttempt = 0
  private var restartTask: Task<Void, Never>?
  public private(set) var isReady = false
  private var v3Channel: String?
  private var v3Requests: AsyncStream<JSONValue>.Continuation?
  public private(set) var irohTransport: JSONValue?
  private var hostId: String?
  private var chromeRegistration: ChromeRegistration?
  private var chromeUpdates: AsyncStream<ChromeStatus>.Continuation?
  private var chromeRetry: Task<Void, Never>?
  private var chromeAttempt = 0
  private var chromeExtensionID: String?
  private var awaitingChromeStop = false
  private var chromeReady = false {
    didSet {
      if isReady, chromeReady != oldValue { notifyReadinessObserver() }
    }
  }
  private var chromeStatus = ChromeStatus() {
    didSet {
      if chromeStatus != oldValue { chromeUpdates?.yield(chromeStatus) }
    }
  }

  /// Each online session owns its own stream. Never replay profiles across a host change.
  public func configureChrome(_ registration: ChromeRegistration?) -> AsyncStream<ChromeStatus>? {
    guard !Task.isCancelled else { return nil }
    stopChrome()
    guard let registration else { return nil }
    let updates = AsyncStream<ChromeStatus>.makeStream(bufferingPolicy: .bufferingNewest(1))
    chromeRegistration = registration
    chromeUpdates = updates.continuation
    startChromeIfNeeded()
    return updates.stream
  }

  private func startChromeIfNeeded() {
    guard let registration = chromeRegistration, isReady, nativeScreenEnabled,
      chromeExtensionID == nil, !awaitingChromeStop, chromeRetry == nil
    else { return }
    do {
      try registration.install()
      guard send(.chrome(registration.extensionID)) else {
        throw DesktopFailure("node_unavailable", "Could not connect Chrome to Okou Desktop.")
      }
      chromeExtensionID = registration.extensionID
    } catch {
      retryChrome(error.localizedDescription)
    }
  }

  private func retryChrome(_ notice: String) {
    guard chromeRetry == nil else { return }
    // A closing port can emit another null snapshot after the stop acknowledgement.
    // Keep accepting the new listener's reply until the retry actually runs.
    chromeStatus.profiles = []
    chromeAttempt += 1
    let delay = restartPolicy.delay(attempt: chromeAttempt)
    chromeRetry = Task {
      do { try await Task.sleep(for: delay) } catch { return }
      guard !Task.isCancelled else { return }
      chromeRetry = nil
      chromeExtensionID = nil
      chromeStatus = ChromeStatus(notice: notice)
      startChromeIfNeeded()
    }
  }

  private func resetChromeRetry() {
    chromeRetry?.cancel()
    chromeRetry = nil
    chromeAttempt = 0
  }

  private func suspendChrome() {
    resetChromeRetry()
    chromeStatus = ChromeStatus()
    // Drain the old listener's snapshots before accepting profiles for the same ID again.
    if !isReady {
      awaitingChromeStop = false
    } else if chromeExtensionID != nil {
      awaitingChromeStop = send(.chrome(nil))
    }
    chromeExtensionID = nil
    chromeReady = false
  }

  private func stopChrome() {
    suspendChrome()
    chromeRegistration = nil
    chromeUpdates?.finish()
    chromeUpdates = nil
  }

  public func manageChrome(profile: String, name: String?) {
    guard chromeStatus.profiles.contains(where: { $0.profileId == profile }) else { return }
    _ = send(.chromeManage(profile: profile, name: name))
  }

  public func refreshLocalAgentHooks() {
    guard isReady else { return }
    _ = send(.refreshLocalAgentHooks)
  }
  private var installationId: String?
  private var irohRelays: [String] = []
  private var irohRelayToken: String?
  private var workspaces: [String: String] = [:]
  private var permissions: JSONValue = .object([
    "accessibility": .bool(false), "screenRecording": .bool(false),
  ])
  private var readinessObserver: (@Sendable () async -> Void)?
  private var relayRefreshObserver: (@Sendable () async -> Void)?

  /// Raises the process soft `RLIMIT_NOFILE` up to `min(rlim_max, OPEN_MAX)` so
  /// macOS GUI launches (which inherit a 256-FD soft limit) do not hit `EMFILE`.
  public static func raiseOpenFileLimit() -> Int? {
    var rl = rlimit()
    guard getrlimit(RLIMIT_NOFILE, &rl) == 0 else { return nil }
    // macOS rejects RLIMIT_NOFILE above OPEN_MAX (10,240) even when rlim_max is RLIM_INFINITY.
    let cap = rlim_t(OPEN_MAX)
    let target = rl.rlim_max < cap ? rl.rlim_max : cap
    if rl.rlim_cur >= target { return Int(rl.rlim_cur) }
    rl.rlim_cur = target
    guard setrlimit(RLIMIT_NOFILE, &rl) == 0 else { return nil }
    return Int(rl.rlim_cur)
  }

  /// Device authorization grants every capability; there is no separate shell switch.
  public func supportedCapabilities() -> [String] {
    guard isAvailable, isReady else { return [] }
    var capabilities = Self.capabilities
    if nativeScreenEnabled { capabilities.append("node.screen.v2") }
    if nativeScreenEnabled && chromeReady { capabilities.append("node.chrome.v2") }
    if irohTransport != nil {
      capabilities.append(NodeProcessManager.nodeTunnelV3Capability)
    }
    return capabilities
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
        let arguments = [
          "desktop", "--api-url", apiURL.absoluteString, "--app-version", appVersion,
        ]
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
    if isReady { return true }
    let id = UUID()
    let timeout = Task {
      try? await Task.sleep(for: Self.readyTimeout)
      readyWaiters.removeValue(forKey: id)?.resume(returning: false)
    }
    defer { timeout.cancel() }
    return await withTaskCancellationHandler {
      await withCheckedContinuation { readyWaiters[id] = $0 }
    } onCancel: {
      timeout.cancel()
    }
  }

  private func finishStarts(ready: Bool) {
    for waiter in readyWaiters.values { waiter.resume(returning: ready) }
    readyWaiters.removeAll()
  }

  /// The bundled node keeps serving until it can atomically close admission.
  public func waitForUpdateWindow() async -> Bool {
    guard wanted, process != nil else { return true }
    guard updateWaiter == nil, send(.prepareUpdate) else { return false }
    stopChrome()
    return await withCheckedContinuation { updateWaiter = $0 }
  }

  private func finishUpdateWait(ready: Bool) {
    updateWaiter?.resume(returning: ready)
    updateWaiter = nil
  }

  /// Strips ephemeral proof signature fields (`proofTimestamp`, `endpointProof`) so
  /// new signatures do not trigger spurious `/state` re-advertisements.
  public static func irohTransportStructuralDescriptor(_ value: JSONValue?) -> JSONValue? {
    guard case .object(var fields) = value else { return value }
    fields.removeValue(forKey: "proofTimestamp")
    fields.removeValue(forKey: "endpointProof")
    return .object(fields)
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

  /// Requests a freshly signed `irohTransport` descriptor from `okou-node` for
  /// every registration and state sync. Never reuses a cached proof
  /// so cache age plus Mac/server clock skew cannot exceed the API's 300 s window.
  public func freshIrohTransport(
    timeout: Duration = .seconds(2)
  ) async -> JSONValue? {
    guard wanted, isReady, send(.refreshIrohTransport) else {
      return nil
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
    return refreshed
  }

  /// Sends GOAWAY, closes stdin, and waits for the node to drain and exit.
  public func stop() async {
    finishStarts(ready: false)
    finishUpdateWait(ready: false)
    resumeIrohRefreshWaiters(nil)
    wanted = false
    restartTask?.cancel()
    restartTask = nil
    isReady = false
    stopChrome()
    irohTransport = nil
    irohRelays = []
    irohRelayToken = nil
    v3Channel = nil
    v3Requests?.finish()
    v3Requests = nil
    hostId = nil
    guard let running = process else { return }
    if !exitWaiters.isEmpty {
      await withCheckedContinuation { exitWaiters.append($0) }
      return
    }
    let generation = processGeneration
    _ = send(.goaway(reason: "shutdown"))
    running.closeInput()
    let timeout = Task {
      do { try await Task.sleep(for: Self.stopTimeout) } catch { return }
      guard generation == processGeneration, let process else { return }
      process.terminate()
      handleExit(generation: generation)
    }
    await withCheckedContinuation { exitWaiters.append($0) }
    timeout.cancel()
  }

  public func setReadinessObserver(_ observer: @escaping @Sendable () async -> Void) {
    readinessObserver = observer
  }

  public func setRelayRefreshObserver(_ observer: @escaping @Sendable () async -> Void) {
    relayRefreshObserver = observer
  }

  public var nativeScreenEnabled: Bool {
    hostId != nil && permissions["accessibility"].bool == true
      && permissions["screenRecording"].bool == true
  }

  public func setHostId(_ id: String?) {
    guard hostId != id else { return }
    if hostId != nil { stopChrome() }
    hostId = id
    sendConfiguration()
    startChromeIfNeeded()
  }

  public func setInstallationId(_ id: String?) {
    guard installationId != id else { return }
    installationId = id
    sendConfiguration()
  }

  public func setIrohRelays(_ relays: [String], token: String? = nil) {
    guard irohRelays != relays || irohRelayToken != token else { return }
    irohRelays = relays
    irohRelayToken = token
    sendConfiguration()
  }

  public func updateWorkspaces(_ mapping: [String: String]) {
    guard workspaces != mapping else { return }
    workspaces = mapping
    sendConfiguration()
  }

  public func updatePermissions(_ value: JSONValue) {
    guard permissions != value else { return }
    let wasEnabled = nativeScreenEnabled
    permissions = value
    if wasEnabled && !nativeScreenEnabled { suspendChrome() }
    sendConfiguration()
    startChromeIfNeeded()
  }

  func startPresence(_ channel: String) -> AsyncStream<JSONValue> {
    let stream = AsyncStream<JSONValue>.makeStream()
    v3Requests?.finish()
    v3Requests = stream.continuation
    v3Channel = channel
    if isReady { _ = send(.v3Presence(channel)) }
    return stream.stream
  }

  func respondToNode(_ id: String, body: JSONValue) {
    _ = send(.v3Response(id, body))
  }

  /// Closes every tunnel session in the node.
  public func revokeAccess() {
    _ = send(.accessRevoked)
  }

  private func launch() {
    guard wanted, process == nil, let launcher else { return }
    processGeneration += 1
    let generation = processGeneration
    do {
      // Keep stdout order, including consecutive stop and start acknowledgements.
      let (output, continuation) = AsyncStream<Data>.makeStream()
      process = try launcher(
        { line in continuation.yield(line) },
        { continuation.finish() })
      Task { [weak self] in
        for await line in output {
          await self?.handleOutput(line, generation: generation)
        }
        await self?.handleExit(generation: generation)
      }
      launchedAt = .now
      sendConfiguration()
    } catch {
      process = nil
      scheduleRestart()
    }
  }

  private func handleOutput(_ line: Data, generation: Int) {
    guard generation == processGeneration, wanted, exitWaiters.isEmpty, process != nil else { return }
    guard let value = try? JSONDecoder().decode(JSONValue.self, from: line) else { return }
    if value["type"].string == "chromeProfiles" {
      if awaitingChromeStop, value["extension"] == .null {
        awaitingChromeStop = false
        startChromeIfNeeded()
        return
      }
      guard let chromeExtensionID else { return }
      if value["extension"].string == chromeExtensionID,
        let envelope = try? JSONDecoder().decode(ChromeProfileEnvelope.self, from: line)
      {
        resetChromeRetry()
        chromeStatus = ChromeStatus(profiles: envelope.profiles)
        chromeReady = true
      } else if value["extension"] == .null {
        chromeReady = false
        retryChrome("Could not start Chrome messaging. Retrying…")
      }
      return
    }
    if value["type"].string == "v3Request" {
      v3Requests?.yield(value)
      return
    }
    if value["type"].string == "irohRelayRefresh" {
      notifyRelayRefreshObserver()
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
    isReady = true
    startChromeIfNeeded()
    if let v3Channel { _ = send(.v3Presence(v3Channel)) }
    finishStarts(ready: true)
    notifyReadinessObserver()
  }

  private func handleExit(generation: Int) {
    guard generation == processGeneration, process != nil else { return }
    finishUpdateWait(ready: false)
    resumeIrohRefreshWaiters(nil)
    process = nil
    for waiter in exitWaiters { waiter.resume() }
    exitWaiters.removeAll()
    v3Requests?.yield(.object([
      "type": .string("v3Request"), "id": .string(UUID().uuidString), "route": .string("v3Offline"),
    ]))
    let wasReady = isReady
    isReady = false
    stopChrome()
    irohTransport = nil
    irohRelayToken = nil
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
        installationId: installationId, irohRelays: irohRelays,
        irohRelayToken: irohRelayToken))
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

  private func notifyRelayRefreshObserver() {
    guard let observer = relayRefreshObserver else { return }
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
    let basePath =
      "/opt/homebrew/bin:/usr/local/bin:\(home.path)/.local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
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

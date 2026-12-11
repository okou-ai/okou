import Darwin
import Foundation
import Security

/// Loopback port and legacy `localToken` the resident node serves.
public struct NodeEndpoint: Equatable, Sendable {
  public let port: Int
  public let token: String

  public init(port: Int, token: String) {
    self.port = port
    self.token = token
  }
}

/// NDJSON control messages Desktop writes to `okou-gateway node` stdin.
///
/// `pipeWake` payloads and `localToken` carry credentials and MUST NOT be
/// written to logs, crash breadcrumbs, or command arguments.
public enum NodeControlMessage: Sendable, Equatable {
  case configure(
    hostId: String?, localToken: String, workspaces: [String: String], permissions: JSONValue,
    shellEnabled: Bool)
  case pipeWake(JSONValue)
  case accessRevoked
  case goaway(reason: String)

  public var line: Data {
    let value: JSONValue
    switch self {
    case .configure(
      let hostId, let localToken, let workspaces, let permissions, let shellEnabled):
      value = .object([
        "type": .string("configure"),
        "hostId": hostId.map(JSONValue.string) ?? .null,
        "localToken": .string(localToken),
        "workspaces": .array(
          workspaces.keys.sorted().map { id in
            JSONValue.object(["id": .string(id), "path": .string(workspaces[id] ?? "")])
          }),
        "permissions": .object([
          "accessibility": .bool(permissions["accessibility"].bool ?? false),
          "screenRecording": .bool(permissions["screenRecording"].bool ?? false),
        ]),
        "shellEnabled": .bool(shellEnabled),
      ])
    case .pipeWake(let payload):
      value = .object(["type": .string("pipeWake"), "payload": payload])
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

  /// Returns the bound port from the node's `ready` line when it speaks protocol v1.
  public static func readyPort(_ line: Data) -> Int? {
    guard let value = try? JSONDecoder().decode(JSONValue.self, from: line),
      value["type"].string == "ready",
      let port = value["port"].number, port.rounded(.towardZero) == port,
      port >= 1, port <= 65_535,
      let minimum = value["protocol"]["min"].number,
      let maximum = value["protocol"]["max"].number,
      minimum <= 1, maximum >= 1
    else { return nil }
    return Int(port)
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

/// Supervises the resident `okou-gateway node` child process.
///
/// Okou.app launches the node directly, so macOS attributes the node's Screen
/// Recording and Accessibility use to Okou.app. The node serves the loopback
/// tunnel and services, and runs every Ably `pipeWake` in-process. If Desktop
/// crashes, the node exits on stdin EOF.
public actor NodeProcessManager {
  // N2: remove — legacy pipe capabilities served by the node's old pipe modes.
  public static let pipeDirectCapability = "pipe.direct"
  public static let directoriesPipeCapability = "directories.pipe"
  public static let nodeTunnelCapability = "node.tunnel.v1"
  private static let readyPollInterval: Duration = .milliseconds(100)
  private static let readyTimeout: Duration = .seconds(5)
  /// The node drains for about 3.5 s after stdin EOF so exec children can exit.
  private static let stopTimeout: Duration = .seconds(5)

  public let isAvailable: Bool
  private let launcher: NodeLauncher?
  private let restartPolicy: NodeRestartPolicy
  private var wanted = false
  private var process: (any NodeProcessHandle)?
  private var processGeneration = 0
  private var launchedAt: ContinuousClock.Instant?
  private var restartAttempt = 0
  private var restartTask: Task<Void, Never>?
  private var endpoint: NodeEndpoint?
  private var localToken: String?
  private var hostId: String?
  /// Desktop's Shell setting; the node keeps `svc:exec` and `tcp` closed without it.
  private var shellEnabled = false
  private var workspaces: [String: String] = [:]
  private var permissions: JSONValue = .object([
    "accessibility": .bool(false), "screenRecording": .bool(false),
  ])
  private var endpointObserver: (@Sendable () async -> Void)?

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
      let executableURL = helpersDirectory.appendingPathComponent("okou-gateway")
      if FileManager.default.isExecutableFile(atPath: executableURL.path) {
        self.isAvailable = true
        self.launcher = Self.makeProcessLauncher(
          executableURL: executableURL,
          arguments: [
            "node", "--api-url", apiURL.absoluteString, "--app-version", appVersion,
          ],
          helpersDirectory: helpersDirectory,
          home: home
        )
        return
      }
    }
    self.isAvailable = false
    self.launcher = nil
  }

  /// Launches the node (once) and waits briefly for its loopback port.
  @discardableResult
  public func start() async -> NodeEndpoint? {
    guard isAvailable else { return nil }
    if !wanted {
      wanted = true
      restartAttempt = 0
      localToken = Self.generateToken()
      launch()
    }
    var waited: Duration = .zero
    while wanted, endpoint == nil, waited < Self.readyTimeout {
      try? await Task.sleep(for: Self.readyPollInterval)
      waited += Self.readyPollInterval
    }
    return endpoint
  }

  /// Sends GOAWAY, closes stdin, and waits for the node to drain and exit.
  public func stop() async {
    wanted = false
    restartTask?.cancel()
    restartTask = nil
    endpoint = nil
    localToken = nil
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

  public func currentEndpoint() -> NodeEndpoint? {
    endpoint
  }

  public func setEndpointObserver(_ observer: @escaping @Sendable () async -> Void) {
    endpointObserver = observer
  }

  public func setHostId(_ id: String?) {
    guard hostId != id else { return }
    hostId = id
    sendConfiguration()
  }

  public func updateWorkspaces(_ mapping: [String: String]) {
    guard workspaces != mapping else { return }
    workspaces = mapping
    sendConfiguration()
  }

  public func setShellEnabled(_ enabled: Bool) {
    guard shellEnabled != enabled else { return }
    shellEnabled = enabled
    sendConfiguration()
  }

  public func updatePermissions(_ value: JSONValue) {
    guard permissions != value else { return }
    permissions = value
    sendConfiguration()
  }

  /// Forwards an Ably `pipeWake` payload; the node validates it and runs the pipe.
  @discardableResult
  public func forwardPipeWake(_ payload: JSONValue) -> Bool {
    guard endpoint != nil else { return false }
    return send(.pipeWake(payload))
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
    guard generation == processGeneration, wanted, endpoint == nil,
      let port = NodeControlMessage.readyPort(line), let localToken
    else { return }
    endpoint = NodeEndpoint(port: port, token: localToken)
    notifyEndpointObserver()
  }

  private func handleExit(generation: Int) {
    guard generation == processGeneration, process != nil else { return }
    process = nil
    let hadEndpoint = endpoint != nil
    endpoint = nil
    if hadEndpoint { notifyEndpointObserver() }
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
    guard let localToken else { return }
    _ = send(
      .configure(
        hostId: hostId, localToken: localToken, workspaces: workspaces, permissions: permissions,
        shellEnabled: shellEnabled))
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

  private func notifyEndpointObserver() {
    guard let observer = endpointObserver else { return }
    Task { await observer() }
  }

  private static func generateToken() -> String {
    var bytes = [UInt8](repeating: 0, count: 32)
    _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
    return bytes.map { String(format: "%02x", $0) }.joined()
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

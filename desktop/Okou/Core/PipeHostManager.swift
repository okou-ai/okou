import Foundation

public enum DirectPipeMode: String, Sendable, Equatable, Hashable {
  case forward
  case remote
  case directories
}

/// Validated `pipeWake` notification payload pushed over Ably.
///
/// `hostSig` and `hostUrl` carry relay authentication credentials and MUST NOT
/// be written to logs, crash breadcrumbs, or command arguments.
public struct PipeWakeRequest: Sendable, Equatable {
  public let pipeId: String
  public let sub: String
  public let port: Int
  public let exp: Int64
  public let hostSig: String
  public let mode: DirectPipeMode
  public let relayUrl: String

  public init(
    pipeId: String,
    sub: String,
    port: Int,
    exp: Int64,
    hostSig: String,
    mode: DirectPipeMode,
    relayUrl: String
  ) {
    self.pipeId = pipeId
    self.sub = sub
    self.port = port
    self.exp = exp
    self.hostSig = hostSig
    self.mode = mode
    self.relayUrl = relayUrl
  }

  public var hostUrl: String? {
    guard var components = URLComponents(string: relayUrl) else { return nil }
    components.path = "/v1/pipes/\(pipeId)"
    components.queryItems = [
      URLQueryItem(name: "role", value: "host"),
      URLQueryItem(name: "sub", value: sub),
      URLQueryItem(name: "port", value: String(port)),
      URLQueryItem(name: "exp", value: String(exp)),
      URLQueryItem(name: "sig", value: hostSig),
    ]
    return components.string
  }

  public static func parse(
    _ payload: JSONValue,
    nowSeconds: Int64 = Int64(Date().timeIntervalSince1970)
  ) -> PipeWakeRequest? {
    guard let object = payload.object,
      let pipeId = object["pipeId"]?.string, isBase64UrlToken43(pipeId),
      let sub = object["sub"]?.string, !sub.isEmpty,
      let portDouble = object["port"]?.number,
      portDouble.isFinite, portDouble.rounded(.towardZero) == portDouble,
      portDouble >= 1, portDouble <= 65_535,
      let expDouble = object["exp"]?.number,
      expDouble.isFinite, expDouble.rounded(.towardZero) == expDouble,
      expDouble > Double(nowSeconds),
      let hostSig = object["hostSig"]?.string, isBase64UrlToken43(hostSig),
      let modeRaw = object["mode"]?.string,
      let mode = DirectPipeMode(rawValue: modeRaw)
    else { return nil }

    let relayUrl = object["relayUrl"]?.string ?? "wss://pipe.okou.site"
    guard isAllowedRelayUrl(relayUrl) else { return nil }

    let request = PipeWakeRequest(
      pipeId: pipeId,
      sub: sub,
      port: Int(portDouble),
      exp: Int64(expDouble),
      hostSig: hostSig,
      mode: mode,
      relayUrl: relayUrl
    )
    guard request.hostUrl != nil else { return nil }
    return request
  }

  private static func isBase64UrlToken43(_ value: String) -> Bool {
    guard value.utf8.count == 43 else { return false }
    return value.utf8.allSatisfy { byte in
      (byte >= 65 && byte <= 90)
        || (byte >= 97 && byte <= 122)
        || (byte >= 48 && byte <= 57)
        || byte == 45
        || byte == 95
    }
  }

  private static func isAllowedRelayUrl(_ value: String) -> Bool {
    guard let components = URLComponents(string: value),
      let scheme = components.scheme?.lowercased(),
      let host = components.host?.lowercased(),
      !host.isEmpty
    else { return false }
    if scheme == "wss" {
      return true
    }
    if scheme == "ws" {
      return host == "127.0.0.1" || host == "localhost" || host == "::1"
    }
    return false
  }
}

public protocol PipeHostProcessHandle: Sendable {
  func terminate()
}

private final class ManagedProcessHandle: PipeHostProcessHandle, @unchecked Sendable {
  private let lock = NSLock()
  private let process: Process

  init(_ process: Process) {
    self.process = process
  }

  func terminate() {
    lock.withLock {
      if process.isRunning {
        process.terminate()
      }
    }
  }
}

public typealias PipeHostLauncher =
  @Sendable (
    _ request: PipeWakeRequest,
    _ onExit: @escaping @Sendable () -> Void
  ) throws -> any PipeHostProcessHandle

/// Manages concurrent bundled `okou-gateway pipe-host` child processes woken by
/// stateless Ably `pipeWake` notifications.
public actor PipeHostManager {
  public static let pipeDirectCapability = "pipe.direct"
  public static let directoriesPipeCapability = "directories.pipe"
  private static let maxRecentPipeIds = 256

  private struct ActivePipe {
    let mode: DirectPipeMode
    let handle: any PipeHostProcessHandle
  }

  public let isAvailable: Bool
  private let launcher: PipeHostLauncher?
  private var active: [String: ActivePipe] = [:]
  private var recentIds: Set<String> = []
  private var recentOrder: [String] = []

  public init(
    helpersDirectory: URL? = nil,
    home: URL = FileManager.default.homeDirectoryForCurrentUser,
    launcher: PipeHostLauncher? = nil
  ) {
    if let launcher {
      self.isAvailable = true
      self.launcher = launcher
      return
    }
    if let helpersDirectory {
      let executableURL = helpersDirectory.appendingPathComponent("okou-gateway")
      if FileManager.default.isExecutableFile(atPath: executableURL.path) {
        self.isAvailable = true
        self.launcher = Self.makeProcessLauncher(
          executableURL: executableURL,
          helpersDirectory: helpersDirectory,
          home: home
        )
        return
      }
    }
    self.isAvailable = false
    self.launcher = nil
  }

  /// Starts a direct pipe host for `request`. Duplicate `pipeId` deliveries are
  /// ignored so idempotent Ably wake retries never spawn a second process.
  @discardableResult
  public func start(_ request: PipeWakeRequest) -> Bool {
    guard isAvailable, let launcher else { return false }
    guard active[request.pipeId] == nil, !recentIds.contains(request.pipeId) else {
      return false
    }
    let pipeId = request.pipeId
    let handle: any PipeHostProcessHandle
    do {
      handle = try launcher(request) { [weak self] in
        Task {
          await self?.handleExit(pipeId: pipeId)
        }
      }
    } catch {
      return false
    }
    recordRecent(pipeId)
    active[pipeId] = ActivePipe(mode: request.mode, handle: handle)
    return true
  }

  public func terminateAll(modes: Set<DirectPipeMode>? = nil) {
    let matchingIds = active.compactMap { id, entry -> String? in
      guard modes == nil || modes?.contains(entry.mode) == true else { return nil }
      return id
    }
    for id in matchingIds {
      if let entry = active.removeValue(forKey: id) {
        entry.handle.terminate()
      }
    }
  }

  public func activeCount() -> Int {
    active.count
  }

  private func handleExit(pipeId: String) {
    active.removeValue(forKey: pipeId)
  }

  private func recordRecent(_ pipeId: String) {
    recentIds.insert(pipeId)
    recentOrder.append(pipeId)
    while recentOrder.count > Self.maxRecentPipeIds {
      let evicted = recentOrder.removeFirst()
      recentIds.remove(evicted)
    }
  }

  private static func makeProcessLauncher(
    executableURL: URL,
    helpersDirectory: URL,
    home: URL
  ) -> PipeHostLauncher {
    return { request, onExit in
      guard let hostUrl = request.hostUrl else {
        throw DesktopFailure("invalid_arguments", "Unable to build relay host URL")
      }
      let process = Process()
      process.executableURL = executableURL
      process.arguments = ["pipe-host", "--mode", request.mode.rawValue]
      process.currentDirectoryURL = home
      process.environment = Self.buildEnvironment(helpersDirectory: helpersDirectory, home: home)

      let stdinPipe = Pipe()
      process.standardInput = stdinPipe
      process.standardOutput = FileHandle.nullDevice
      process.standardError = FileHandle.nullDevice
      process.terminationHandler = { _ in
        onExit()
      }

      try process.run()

      // Deliver the signed host URL via stdin only so it never appears in ps/argv.
      let writeHandle = stdinPipe.fileHandleForWriting
      do {
        try writeHandle.write(contentsOf: Data("\(hostUrl)\n".utf8))
        try writeHandle.close()
      } catch {
        try? writeHandle.close()
        if process.isRunning {
          process.terminate()
        }
        throw error
      }

      return ManagedProcessHandle(process)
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

import Darwin
import Foundation

public actor CommandExecutor {
  public static let capabilities = [
    PipeHostManager.directoriesPipeCapability,
    PipeHostManager.pipeDirectCapability,
  ]
  public let directories: DirectoryBrowser
  public let pipeHosts: PipeHostManager
  private let permissionsProvider: DesktopPermissions
  private var shellEnabled = false
  private var shellPolicyRevision = -1

  public init(
    directories: DirectoryBrowser = DirectoryBrowser(),
    permissions: DesktopPermissions = DesktopPermissions(),
    pipeHosts: PipeHostManager = PipeHostManager()
  ) {
    self.directories = directories
    self.permissionsProvider = permissions
    self.pipeHosts = pipeHosts
  }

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

  public func configureShell(enabled: Bool, policyRevision: Int) async {
    guard policyRevision >= shellPolicyRevision else { return }
    shellPolicyRevision = policyRevision
    guard enabled != shellEnabled else { return }
    shellEnabled = enabled
    if !enabled {
      await pipeHosts.terminateAll(modes: [.remote, .forward])
    }
  }

  public func supportedCapabilities() -> [String] {
    guard pipeHosts.isAvailable else { return [] }
    var supported = [PipeHostManager.directoriesPipeCapability]
    if shellEnabled {
      supported.append(PipeHostManager.pipeDirectCapability)
    }
    return supported
  }

  @discardableResult
  public func handlePipeWake(_ payload: JSONValue) async -> Bool {
    guard pipeHosts.isAvailable, let request = PipeWakeRequest.parse(payload) else {
      return false
    }
    switch request.mode {
    case .directories:
      break
    case .remote, .forward:
      guard shellEnabled else { return false }
    }
    return await pipeHosts.start(request)
  }

  public func terminateActivePipes() async {
    await pipeHosts.terminateAll()
  }

  public func permissions() async -> JSONValue {
    permissionsProvider.state()
  }

  public func requestPermission(screenRecording: Bool) async -> JSONValue {
    await permissionsProvider.request(screenRecording: screenRecording)
  }

  public func stop() async {
    await terminateActivePipes()
  }
}

extension Duration {
  public var seconds: Double { Double(components.seconds) + Double(components.attoseconds) / 1e18 }
}

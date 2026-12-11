import Darwin
import Foundation

public actor CommandExecutor {
  public static let capabilities = [
    NodeProcessManager.directoriesPipeCapability,
    NodeProcessManager.pipeDirectCapability,
    NodeProcessManager.nodeTunnelCapability,
  ]
  public let directories: DirectoryBrowser
  public let node: NodeProcessManager
  private let permissionsProvider: DesktopPermissions

  public init(
    directories: DirectoryBrowser = DirectoryBrowser(),
    permissions: DesktopPermissions = DesktopPermissions(),
    node: NodeProcessManager = NodeProcessManager()
  ) {
    self.directories = directories
    self.permissionsProvider = permissions
    self.node = node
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

  /// Device authorization grants every capability; there is no separate shell switch.
  public func supportedCapabilities() async -> [String] {
    guard node.isAvailable else { return [] }
    var supported = [
      NodeProcessManager.directoriesPipeCapability, NodeProcessManager.pipeDirectCapability,
    ]
    if await node.currentEndpoint() != nil {
      supported.append(NodeProcessManager.nodeTunnelCapability)
    }
    return supported
  }

  /// Forwards an Ably `pipeWake` to the node, which validates the payload and grant.
  @discardableResult
  public func handlePipeWake(_ payload: JSONValue) async -> Bool {
    guard node.isAvailable, let mode = payload["mode"].string else { return false }
    switch mode {
    case "tunnel":
      break
    // N2: remove — legacy directories/remote/forward pipe modes. They serve web
    // tabs and CLIs from before the node tunnel, and current ones while the
    // `nodeTunnel` switch is off. Gates (docs/fallback.md section 7): the switch
    // is on for everyone and removed; the web client floor excludes pre-tunnel
    // builds; pre-tunnel CLI instances have drained.
    case "directories", "remote", "forward":
      break
    default:
      return false
    }
    return await node.forwardPipeWake(payload)
  }

  public func terminateActivePipes() async {
    await node.revokeAccess()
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

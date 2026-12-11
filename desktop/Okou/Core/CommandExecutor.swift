import Foundation

public actor CommandExecutor {
  public static let capabilities = DirectoryBrowser.capabilities + ShellSessions.capabilities
  public let shells: ShellSessions
  public let directories: DirectoryBrowser
  public let pipeHosts: PipeHostManager
  private let permissionsProvider: DesktopPermissions
  private let directoryLister: @Sendable (String?, TimeInterval) async -> JSONValue
  private var shellPermissionId: String?
  private var shellPolicyRevision = -1
  private var shellConfigurationRevision = 0

  public init(
    shells: ShellSessions = ShellSessions(),
    directories: DirectoryBrowser = DirectoryBrowser(),
    permissions: DesktopPermissions = DesktopPermissions(),
    pipeHosts: PipeHostManager = PipeHostManager()
  ) {
    self.shells = shells
    self.directories = directories
    self.permissionsProvider = permissions
    self.pipeHosts = pipeHosts
    self.directoryLister = { path, budget in
      await directories.list(path: path, budget: budget)
    }
  }

  init(
    shells: ShellSessions = ShellSessions(),
    directories: DirectoryBrowser = DirectoryBrowser(),
    permissions: DesktopPermissions = DesktopPermissions(),
    pipeHosts: PipeHostManager = PipeHostManager(),
    directoryLister: @escaping @Sendable (String?, TimeInterval) async -> JSONValue
  ) {
    self.shells = shells
    self.directories = directories
    self.permissionsProvider = permissions
    self.pipeHosts = pipeHosts
    self.directoryLister = directoryLister
  }

  public func configureShell(enabled: Bool, policyRevision: Int) async {
    guard policyRevision >= shellPolicyRevision else { return }
    shellPolicyRevision = policyRevision
    guard enabled != (shellPermissionId != nil) else { return }
    shellPermissionId = enabled ? UUID().uuidString.lowercased() : nil
    shellConfigurationRevision += 1
    await shells.configure(permissionId: shellPermissionId, revision: shellConfigurationRevision)
    if !enabled {
      await pipeHosts.terminateAll(modes: [.remote, .forward])
    }
  }

  public func supportedCapabilities() -> [String] {
    var supported = DirectoryBrowser.capabilities
    if pipeHosts.isAvailable {
      supported.append(PipeHostManager.directoriesPipeCapability)
    }
    guard let shellPermissionId else { return supported }
    supported.append(contentsOf: ShellSessions.capabilities)
    supported.append("shell.permission:\(shellPermissionId)")
    if pipeHosts.isAvailable {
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
      guard shellPermissionId != nil else { return false }
    }
    return await pipeHosts.start(request)
  }

  public func retireShellSessions(reason: String = "host_stopped") async {
    shellPermissionId = shellPermissionId.map { _ in UUID().uuidString.lowercased() }
    shellConfigurationRevision += 1
    await shells.configure(
      permissionId: shellPermissionId, revision: shellConfigurationRevision, reason: reason)
    await pipeHosts.terminateAll()
  }

  public func permissions() async -> JSONValue {
    permissionsProvider.state()
  }

  public func requestPermission(screenRecording: Bool) async -> JSONValue {
    await permissionsProvider.request(screenRecording: screenRecording)
  }

  public func execute(
    _ command: ComputerUseCommandClaim.Command, claimStarted: ContinuousClock.Instant
  ) async -> JSONValue {
    do {
      let kind = command.kind.rawValue
      if ShellSessions.capabilities.contains(kind) {
        let budget = try CommandBudget(command: command, claimStarted: claimStarted)
        guard budget.remaining > 0 else {
          throw DesktopFailure("command_timeout", "Shell operation expired before dispatch")
        }
        guard let shellPermissionId,
          command.payload.shellPermissionId == shellPermissionId
        else {
          throw DesktopFailure(
            "permission_denied", "Shell is unavailable or its permission changed")
        }
        return await shells.execute(
          kind: command.kind, payload: command.payload, budget: budget.remaining)
      }
      if DirectoryBrowser.capabilities.contains(kind) {
        let budget = try CommandBudget(command: command, claimStarted: claimStarted)
        guard budget.remaining > 0 else {
          throw DesktopFailure("command_timeout", "Directory listing expired before dispatch")
        }
        return await directoryLister(command.payload.path, budget.remaining)
      }
      throw DesktopFailure("unsupported_command", "Unsupported command: \(kind)")
    } catch let failure as DesktopFailure {
      return failure.response
    } catch is CancellationError {
      return DesktopFailure(
        "command_timeout",
        "Command authority was retired; completion may be unknown. Do not replay automatically."
      ).response
    } catch {
      return DesktopFailure("unsupported_command", error.localizedDescription).response
    }
  }

  public func stop() async {
    await retireShellSessions()
  }
}

public struct CommandBudget: Sendable {
  private let deadline: ContinuousClock.Instant
  public init(
    command: ComputerUseCommandClaim.Command, claimStarted: ContinuousClock.Instant
  ) throws {
    // The contract allows a null timeout; the API then applies its own maximum.
    let timeout = command.timeoutMs.map(Double.init) ?? 120_000
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    guard timeout >= 1000, timeout <= 120_000,
      let created = formatter.date(from: command.createdAt),
      let claimed = command.claimedAt.flatMap(formatter.date(from:)), claimed >= created
    else {
      throw DesktopFailure(
        "command_timeout", "Claim lacks a valid execution deadline; no action was dispatched")
    }
    let transport = claimStarted.duration(to: .now).seconds
    let remaining = max(0, timeout / 1000 - claimed.timeIntervalSince(created) - transport)
    deadline = .now.advanced(by: .seconds(max(0, remaining - min(1, remaining / 10))))
  }
  public var remaining: TimeInterval { max(0, ContinuousClock.now.duration(to: deadline).seconds) }
}

extension Duration {
  public var seconds: Double { Double(components.seconds) + Double(components.attoseconds) / 1e18 }
}

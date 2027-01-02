import Foundation

public struct DesktopSessionIdentity: Sendable, Equatable {
  public let userId: String
  public let sessionId: String
  public let organizationId: String?

  public init(userId: String, sessionId: String, organizationId: String?) {
    self.userId = userId
    self.sessionId = sessionId
    self.organizationId = organizationId
  }
}

public struct DesktopSessionSnapshot: Sendable, Equatable {
  public let loaded: Bool
  public let active: Bool
  public let identity: DesktopSessionIdentity?
  public let email: String?
  public let organizationName: String?

  public init(
    loaded: Bool, active: Bool, identity: DesktopSessionIdentity?,
    email: String? = nil, organizationName: String? = nil, expiresAt: Date? = nil
  ) {
    self.loaded = loaded
    // The cached SDK status can still be active after the absolute session deadline.
    self.active = active && (expiresAt ?? .distantFuture) > Date()
    self.identity = identity
    self.email = email
    self.organizationName = organizationName
  }
}

/// OkouNative owns Clerk. Core consumes session values through this boundary.
@MainActor
public protocol DesktopSessionSource: Sendable {
  var snapshot: DesktopSessionSnapshot { get }
  func updates() -> AsyncStream<DesktopSessionSnapshot>
  func token(forceRefresh: Bool) async throws -> String?
  func refresh() async throws
  func stop()
}

public struct DesktopSessionState: Sendable {
  public var preparing = true
  public var retryingConnection = false
  public var identity: DesktopSessionIdentity?
  public var canAuthenticateHost = false
  public var email = ""
  public var organizationName: String?
  // A missing response grants no capabilities, but only a successful
  // response can select a workspace's main window.
  fileprivate var workspaceFeatures: Set<String>?
  private var enabledFeatures: Set<String> { workspaceFeatures ?? [] }
  public var developerToolsAvailable: Bool { enabledFeatures.contains("_debug") }
  public var chromeAvailable: Bool { enabledFeatures.contains("okouChromeExtension") }
  public var computersAvailable: Bool { enabledFeatures.contains("desktopComputers") }
  public var approvalPopupAvailable: Bool { enabledFeatures.contains("desktopApprovalPopup") }

  public enum Destination: Equatable, Sendable {
    case connecting, signIn, workspace, retry, status, chat
  }

  public var destination: Destination {
    if preparing { return .connecting }
    guard let identity else { return .signIn }
    guard canAuthenticateHost, identity.organizationId != nil else { return .workspace }
    guard let workspaceFeatures else { return error == nil ? .connecting : .retry }
    return workspaceFeatures.contains("desktopWebChat") ? .chat : .status
  }

  public var webChatIdentity: DesktopSessionIdentity? { destination == .chat ? identity : nil }
  public var error: String?
  public var updateRequired = false
  public var minimumSupportedVersion: String?
  public init() {}
  public var signedIn: Bool { identity != nil }
}

@MainActor
public final class DesktopSessionCoordinator {
  public private(set) var state = DesktopSessionState()
  public private(set) var requiresReconnect = false
  private let source: any DesktopSessionSource
  private let api: APIClient
  private let stopHost: @MainActor @Sendable () async -> Void
  private let onChange: @MainActor @Sendable (DesktopSessionState) -> Void
  private var observed: DesktopSessionSnapshot?
  private var verifiedIdentity: DesktopSessionIdentity?
  private var generation = 0
  private var paused = false
  private var stopped = false
  private var updatesTask: Task<Void, Never>?
  private var refreshTask: Task<Void, Never>?
  private var retirementTask: Task<Void, Never>?
  private var retryTask: Task<Void, Never>?
  private var pendingRefresh = false
  private var pendingSourceRefresh = false
  private var recoveryAttempt = 0

  public init(
    source: any DesktopSessionSource, api: APIClient,
    stopHost: @escaping @MainActor @Sendable () async -> Void,
    onChange: @escaping @MainActor @Sendable (DesktopSessionState) -> Void
  ) {
    self.source = source
    self.api = api
    self.stopHost = stopHost
    self.onChange = onChange
  }

  public func start() async {
    guard updatesTask == nil, !stopped else { return }
    // Subscribe before sampling so an activation during startup cannot be lost.
    let updates = source.updates()
    updatesTask = Task { [weak self] in
      for await _ in updates {
        guard let self, !Task.isCancelled else { return }
        self.receiveSnapshot()
      }
    }
    await synchronize(refreshSource: !source.snapshot.loaded)
  }

  public func synchronize(refreshSource: Bool = false) async {
    guard !paused, !stopped else { return }
    receiveSnapshot()
    requestRefresh(refreshSource: refreshSource)
    while let task = refreshTask { await task.value }
  }

  /// A helper event can arrive before Clerk's observation callback.
  public func validateChatSession(_ owner: DesktopSessionIdentity) -> Bool {
    guard !paused, !stopped, state.webChatIdentity == owner else { return false }
    let snapshot = source.snapshot
    guard snapshot.active, snapshot.identity == owner else {
      receiveSnapshot()
      return false
    }
    return true
  }

  public func validateApprovalSession(_ owner: DesktopSessionIdentity) -> Bool {
    guard !paused, !stopped, state.canAuthenticateHost, state.approvalPopupAvailable,
      state.identity == owner
    else { return false }
    let snapshot = source.snapshot
    guard snapshot.active, snapshot.identity == owner else {
      receiveSnapshot()
      return false
    }
    return true
  }

  public enum ChatRecovery: Equatable {
    case ignore, reopen, showFailure
  }

  public func recoverChatSession(
    for owner: DesktopSessionIdentity, allowRetry: Bool
  ) async -> ChatRecovery {
    guard validateChatSession(owner) else { return .ignore }
    // The Web session has its own lifetime. Only Native can authorize a fresh transfer.
    await synchronize(refreshSource: true)
    guard !Task.isCancelled, validateChatSession(owner) else { return .ignore }
    return allowRetry && !state.retryingConnection ? .reopen : .showFailure
  }

  private func receiveSnapshot() {
    guard !paused, !stopped else { return }
    let snapshot = source.snapshot
    let previous = observed
    observed = snapshot
    let changed =
      previous?.identity != snapshot.identity || previous?.active != snapshot.active
    if changed {
      generation += 1
      refreshTask?.cancel()
      retryTask?.cancel()
      retryTask = nil
      recoveryAttempt = 0
      verifiedIdentity = nil
      state = DesktopSessionState()
      state.preparing = !snapshot.loaded || (snapshot.active && snapshot.identity != nil)
      if previous?.identity != nil, retirementTask == nil {
        retirementTask = Task { await stopHost() }
      }
      publish()
      requestRefresh()
    } else if previous?.loaded != snapshot.loaded {
      requestRefresh()
    } else if verifiedIdentity == snapshot.identity {
      // Profile/token events update presentation without restarting the HTTP pipeline.
      if let email = snapshot.email { state.email = email }
      if let name = snapshot.organizationName { state.organizationName = name }
      publish()
    }
  }

  private func requestRefresh(refreshSource: Bool = false) {
    guard !paused, !stopped else { return }
    // Same-scope activation and SDK events share the request already in flight.
    if let refreshTask, !refreshSource, !refreshTask.isCancelled { return }
    pendingRefresh = true
    pendingSourceRefresh = pendingSourceRefresh || refreshSource
    retryTask?.cancel()
    retryTask = nil
    guard refreshTask == nil else { return }
    refreshTask = Task { await runRefresh() }
  }

  private func runRefresh() async {
    defer {
      refreshTask = nil
      if pendingRefresh, !paused, !stopped { requestRefresh() }
    }
    let current = generation
    let refreshSource = pendingSourceRefresh
    pendingRefresh = false
    pendingSourceRefresh = false
    do {
      if refreshSource {
        try await boundedSourceRefresh()
        try checkLifetime(current)
        receiveSnapshot()
        // SDK refresh may have changed the identity and retired this request.
        try checkLifetime(current)
      }
      if let retirementTask {
        await retirementTask.value
        self.retirementTask = nil
      }
      try checkLifetime(current)
      let snapshot = source.snapshot
      guard snapshot.loaded else { return }
      guard snapshot.active, let identity = snapshot.identity else {
        verifiedIdentity = nil
        state = DesktopSessionState()
        state.preparing = false
        publish()
        return
      }
      let me = try await authenticatedGet(ApiRoutes.authMe, identity: identity, generation: current)
      if await reject(me, identity: identity, generation: current) { return }
      guard me.status == 200 else {
        throw DesktopFailure("network_error", String(localized: "We couldn’t verify your account. Try again."))
      }
      guard let user = try? me.decode(AuthenticatedUser.self), user.userId == identity.userId,
        user.sessionId == identity.sessionId, user.orgId == identity.organizationId
      else {
        await invalidate(generation: current)
        throw DesktopFailure(
          "invalid_response", "Desktop account response does not match its session")
      }
      let email = user.email
      var name = source.snapshot.organizationName
      if let orgId = identity.organizationId, name == nil {
        // A restored SDK client may not yet contain its active organization resource.
        let org = try await authenticatedGet(ApiRoutes.org, identity: identity, generation: current)
        if await reject(org, identity: identity, generation: current) { return }
        if org.status == 404 {
          await invalidate(generation: current)
          return
        }
        guard org.status == 200, let workspace = try? org.decode(CurrentOrganization.self),
          workspace.id == orgId
        else { throw DesktopFailure("invalid_response", "Unable to verify Desktop workspace") }
        name = workspace.name
      }
      try checkIdentity(identity, generation: current)
      verifiedIdentity = identity
      state.identity = identity
      state.canAuthenticateHost = identity.organizationId != nil
      state.email = source.snapshot.email ?? email
      state.organizationName = name
      state.retryingConnection = false
      state.preparing = false
      // A profile event can publish the current state during this request. Keep the
      // verified workspace's switches until its new response is ready.
      var enabled: Set<String> = []
      if identity.organizationId != nil {
        let switches = try await authenticatedGet(
          ApiRoutes.enabledFeatureSwitches, identity: identity, generation: current)
        if switches.status == 403 {
          try checkIdentity(identity, generation: current)
          state.workspaceFeatures = nil
          state.error = "Desktop feature switches are unavailable."
          publish()
          return
        }
        if await reject(switches, identity: identity, generation: current) { return }
        try checkIdentity(identity, generation: current)
        guard switches.status == 200 else {
          throw DesktopFailure("network_error", "Unable to refresh Desktop feature switches")
        }
        enabled = Set(try switches.decode(EnabledFeatureSwitches.self).enabled)
      }
      try checkIdentity(identity, generation: current)
      state.workspaceFeatures = enabled
      state.error = nil
      recoveryAttempt = 0
      publish()
    } catch is CancellationError {
    } catch {
      guard current == generation, !paused, !stopped else { return }
      let code = (error as? DesktopFailure)?.code
      let authenticationFailed = code == "unauthenticated"
      if authenticationFailed { await invalidate(generation: current) }
      guard current == generation, !paused, !stopped else { return }
      // A restored session still needs server verification before it can authorize the host.
      state.retryingConnection = code == "network_error" || error is URLError
      state.preparing = state.retryingConnection && !state.signedIn
      state.error = error.localizedDescription
      if state.retryingConnection {
        // Keep only the last verified window choice during an outage. A new
        // session or workspace starts with fresh state and no window choice.
        state.workspaceFeatures?.formIntersection(["desktopWebChat"])
      } else {
        state.workspaceFeatures = nil
      }
      publish()
      scheduleRetry(refreshSource: authenticationFailed)
    }
  }

  private func authenticatedGet(
    _ route: ApiRoute, identity: DesktopSessionIdentity, generation current: Int
  ) async throws -> APIResponse {
    let response = try await api.authenticatedRequest(
      route, timeout: 10,
      tokenProvider: { forceRefresh in
        try await self.readToken(
          identity: identity, generation: current, forceRefresh: forceRefresh)
      })
    try checkIdentity(identity, generation: current)
    return response
  }

  private func readToken(
    identity: DesktopSessionIdentity, generation current: Int, forceRefresh: Bool
  ) async throws -> String {
    try checkIdentity(identity, generation: current)
    guard let token = try await source.token(forceRefresh: forceRefresh) else {
      throw DesktopFailure("unauthenticated", "Desktop session is no longer signed in")
    }
    try checkIdentity(identity, generation: current)
    return token
  }

  public func token(forceRefresh: Bool) async throws -> String {
    guard !stopped, let identity = verifiedIdentity, identity.organizationId != nil else {
      throw DesktopFailure("unauthenticated", "Sign in and select a workspace before going online")
    }
    let snapshot = source.snapshot
    guard snapshot.active, snapshot.identity == identity else {
      receiveSnapshot()
      throw DesktopFailure("unauthenticated", "Desktop account changed. Reconnect to continue.")
    }
    return try await readToken(
      identity: identity, generation: generation, forceRefresh: forceRefresh)
  }

  /// Local auth mutations retain the old SDK session until claimed work has drained.
  public func transition(
    _ action: @MainActor @Sendable () async throws -> Void
  ) async throws {
    guard !stopped, !paused else { throw CancellationError() }
    paused = true
    generation += 1
    pendingRefresh = false
    pendingSourceRefresh = false
    refreshTask?.cancel()
    retryTask?.cancel()
    retryTask = nil
    await stopHost()
    if let retirementTask {
      await retirementTask.value
      self.retirementTask = nil
    }
    guard !stopped else { throw CancellationError() }
    do {
      try await action()
      requiresReconnect = false
    } catch {
      requiresReconnect = true
      await resumeAfterTransition()
      throw error
    }
    await resumeAfterTransition()
  }

  private func resumeAfterTransition() async {
    guard !stopped else { return }
    // The old host was already drained before the SDK mutation.
    observed = nil
    verifiedIdentity = nil
    state = DesktopSessionState()
    paused = false
    publish()
    await synchronize()
  }

  public func authorityRejected(_ failure: HostAuthorityFailure) {
    guard !paused, !stopped else { return }
    requiresReconnect = true
    if failure == .permissionDenied {
      state.workspaceFeatures = nil
      publish()
    }
    requestRefresh(refreshSource: failure == .authentication)
  }

  public func prepareForReconnect() async {
    guard !paused, !stopped, state.canAuthenticateHost else { return }
    requiresReconnect = false
    await stopHost()
  }

  private func reject(
    _ response: APIResponse, identity: DesktopSessionIdentity, generation current: Int
  ) async -> Bool {
    guard !stopped, current == generation,
      source.snapshot.active, source.snapshot.identity == identity
    else { return true }
    guard [401, 403, 426].contains(response.status) else { return false }
    requiresReconnect = true
    if response.status == 403 {
      verifiedIdentity = nil
      state = DesktopSessionState()
      state.preparing = false
      state.identity = identity
      state.email = source.snapshot.email ?? ""
      state.organizationName = source.snapshot.organizationName
      state.error = String(localized: "Computer access is unavailable here. Try another workspace.")
      publish()
      await stopHost()
      return true
    }
    await invalidate(generation: current)
    guard current == generation else { return true }
    if response.status == 426 {
      state.updateRequired = true
      state.minimumSupportedVersion =
        (try? response.decode(DesktopUpgradeRequired.self))?.minimumSupportedVersion
    }
    state.error =
      response.status == 426
      ? "This version of Okou must be updated." : "Sign in and select an available workspace."
    publish()
    return true
  }

  private func invalidate(generation current: Int) async {
    guard !stopped, current == generation else { return }
    verifiedIdentity = nil
    state = DesktopSessionState()
    state.preparing = false
    publish()
    await stopHost()
  }

  private func checkLifetime(_ current: Int) throws {
    try Task.checkCancellation()
    guard !stopped, current == generation else { throw CancellationError() }
  }

  private func checkIdentity(_ identity: DesktopSessionIdentity, generation current: Int) throws {
    try checkLifetime(current)
    let snapshot = source.snapshot
    guard snapshot.active, snapshot.identity == identity else {
      receiveSnapshot()
      throw CancellationError()
    }
  }

  private func boundedSourceRefresh() async throws {
    try await withThrowingTaskGroup(of: Void.self) { group in
      group.addTask { try await self.source.refresh() }
      group.addTask {
        try await Task.sleep(for: .seconds(10))
        throw DesktopFailure("network_error", String(localized: "Account verification timed out. Try again."))
      }
      defer { group.cancelAll() }
      try await group.next()
    }
  }

  private func scheduleRetry(refreshSource: Bool) {
    guard retryTask == nil else { return }
    recoveryAttempt += 1
    let delay = min(60, 2 * pow(2, Double(min(recoveryAttempt - 1, 5))))
    retryTask = Task {
      do { try await Task.sleep(for: .seconds(delay)) } catch { return }
      guard !paused, !stopped else { return }
      retryTask = nil
      requestRefresh(refreshSource: refreshSource || !source.snapshot.loaded)
    }
  }

  private func publish() { onChange(state) }

  public func stop() async {
    stopped = true
    generation += 1
    pendingRefresh = false
    updatesTask?.cancel()
    retryTask?.cancel()
    refreshTask?.cancel()
    source.stop()
    await updatesTask?.value
    await refreshTask?.value
    await retirementTask?.value
    updatesTask = nil
    retryTask = nil
    refreshTask = nil
    retirementTask = nil
  }
}

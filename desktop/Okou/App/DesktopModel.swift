import AppKit
import ClerkKit
import Combine
import Darwin
import IOKit.pwr_mgt
import OkouCore
import Security

struct DesktopConfiguration: Decodable {
  let platformUrl: URL
  let clerkPublishableKey: String
  let product: String
  var isDevelopmentPreview: Bool {
    Bundle.main.bundleIdentifier == "ai.okou.desktop.dev" && clerkPublishableKey.hasPrefix("pk_test_")
  }
  var apiURL: URL { ServiceOrigin.api(for: platformUrl, usePreviewGateway: isDevelopmentPreview) }
  static func load() throws -> DesktopConfiguration {
    guard let url = Bundle.main.url(forResource: "desktop-runtime-config", withExtension: "json")
    else {
      throw DesktopFailure(
        "invalid_configuration", "The packaged Desktop runtime configuration is missing")
    }
    let value = try JSONDecoder().decode(Self.self, from: Data(contentsOf: url))
    guard value.product == "okou", value.clerkPublishableKey.hasPrefix("pk_"),
      value.platformUrl.scheme == "https" || value.platformUrl.host == "localhost"
    else {
      throw DesktopFailure("invalid_configuration", "Invalid Desktop runtime configuration")
    }
    return value
  }
  func profile() throws -> DesktopProfile {
    guard let name = Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String,
      !name.isEmpty, let bundleID = Bundle.main.bundleIdentifier
    else { throw DesktopFailure("invalid_configuration", "Desktop bundle metadata is missing") }
    let support = URL.applicationSupportDirectory
    let previewID =
      isDevelopmentPreview
      ? ProcessInfo.processInfo.environment["OKOU_DESKTOP_PREVIEW_PROFILE"] : nil
    let applicationIdentifier = SecTaskCreateFromSelf(nil).flatMap {
      SecTaskCopyValueForEntitlement($0, "com.apple.application-identifier" as CFString, nil) as? String
    }
    return try DesktopProfile(
      directory: support.appendingPathComponent(name), bundleIdentifier: bundleID,
      previewID: previewID, applicationIdentifier: applicationIdentifier)
  }
}

@MainActor
final class DesktopModel: ObservableObject {
  @Published var compatibility: DesktopCompatibility
  @Published var upgradePhase: DesktopUpgradePhase = .checking
  @Published var compatibilityChecking = false
  var showAccessWindow: (() -> Void)?
  var requestRequiredUpdate: (() -> Void)?
  var checkForUpdates: (() -> Void)?
  var requestRemoteUpdate: (() -> Void)?
  private var compatibilityTask: Task<Void, Never>?
  private var drainTask: Task<Void, Never>?
  private var compatibilityRevision = 0
  @Published var preparing = true
  var connectionNotice: String? {
    guard let state = sessionCoordinator?.state, state.retryingConnection, state.error == error
    else { return nil }
    return String(localized: "Can’t reach Okou. Check your network connection. Retrying automatically…")
  }
  @Published var signedIn = false
  @Published var email = ""
  @Published var organizationID: String?
  @Published var organization: String?
  @Published var organizations: [(id: String, name: String)] = []
  @Published var showWorkspaces = false {
    didSet { if oldValue != showWorkspaces { didChange?() } }
  }
  @Published var signingIn = false
  @Published var showSignInSheet = false
  private var signInDismissal: CheckedContinuation<Void, Never>?
  @Published var permissions: JSONValue = .object([
    "accessibility": .bool(false), "screenRecording": .bool(false),
  ])
  @Published var runtime = RuntimeState()
  @Published var accessNow = Date()
  @Published var accessUpdating = false
  @Published var accessError: String?
  private var accessTickerTask: Task<Void, Never>?
  @Published var error: String?
  @Published var busy = false
  @Published var keepAwake = false
  @Published var chromeAvailable = false
  @Published var chromeProfiles: [ChromeProfile] = []
  @Published var chromeNotice: String?
  private let chromeNode: NodeProcessManager
  private var chromeConnectionTask: Task<Void, Never>?
  private var chromeRegistration: ChromeRegistration? {
    guard let id = Bundle.main.object(forInfoDictionaryKey: "OkouChromeExtensionID") as? String
    else { return nil }
    return ChromeRegistration(
      extensionID: id, development: Bundle.main.bundleIdentifier == "ai.okou.desktop.dev",
      helper: Self.helpersDirectoryURL.appendingPathComponent("okou-node"),
      support: FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0])
  }
  @Published var canCheckForUpdates = false
  var availableUpdateVersion: String?
  @Published var showDiagnostics = false
  let computers = ComputersModel()
  @Published private(set) var computersAvailable = false
  @Published private(set) var approvalPopupAvailable = false
  var pendingApprovalCount: Int { approvalPopup.pending.count }
  @Published private(set) var windowMode: WindowMode = .status
  @Published var logsSidebarWidth: CGFloat = CGFloat(LogsLayout.defaultSidebarWidth)
  @Published var logsDetailHeight: CGFloat = CGFloat(LogsLayout.defaultDetailHeight)
  @Published var logsClearedBefore: Date?
  @Published var remoteActivityEntries: [CommandLogEntry] = []
  private lazy var remoteActivityWatcher = RemoteActivityWatcher { [weak self] entries in
    guard let self, remoteActivityEntries != entries else { return }
    remoteActivityEntries = entries
  }
  private var promptedPermissions: Set<String> = []
  let configuration: DesktopConfiguration
  private let profile: DesktopProfile
  let preferences: Preferences
  private let permissionsProvider = DesktopPermissions()
  let api: APIClient
  let version: String
  let deviceName = Host.current().localizedName ?? ProcessInfo.processInfo.hostName
  private var host: HostRuntime!
  let chat: DesktopChat
  let approvalPopup: DesktopApprovalPopup
  private var approvalUpdates: ApprovalUpdates?
  private var approvalUpdatesOwner: DesktopSessionIdentity?
  enum ChatPane { case opening, failure, permissions, chrome }
  @Published var chatPane: ChatPane = .opening {
    didSet { if oldValue != chatPane { didChange?() } }
  }
  var showChat: (() -> Void)?
  var destination: DesktopSessionState.Destination {
    if preparing { return .connecting }
    if showWorkspaces { return .workspace }
    if signingIn && signedIn { return .connecting }
    return sessionCoordinator.state.destination
  }
  var chatIdentity: DesktopSessionIdentity? {
    guard workspaceReady, destination == .chat else { return nil }
    return sessionCoordinator.state.webChatIdentity
  }
  var showsWelcome: Bool {
    guard !compatibility.required else { return false }
    switch destination {
    case .signIn, .connecting, .retry: return true
    case .workspace, .status, .chat: return false
    }
  }
  private var localConnectionKey: String? {
    guard let identity = lastSessionIdentity, let org = identity.organizationId else { return nil }
    return "localHost.\(identity.userId).\(org)"
  }
  var localDeviceId: String? {
    runtime.deviceId ?? localConnectionKey.flatMap { preferences.string($0) }
  }
  var chatComputer: DesktopChat.Computer {
    DesktopChat.Computer(
      name: deviceName, version: version, deviceId: localDeviceId,
      status: runtime.status, permissionsReady: permissionsReady, chromeAvailable: chromeAvailable,
      chromeProfiles: chromeProfiles.count, computersAvailable: computersAvailable,
      canCheckForUpdates: canCheckForUpdates, availableUpdateVersion: availableUpdateVersion,
      busy: busy,
      access: accessState.flatMap { $0.services.isEmpty ? nil : $0.accessLabel(at: accessNow) },
      settings: .init(
        keepAwake: keepAwake, accessibility: permissions["accessibility"].bool == true,
        screenRecording: permissions["screenRecording"].bool == true, accessUpdating: accessUpdating,
        accessError: accessError, profiles: chromeProfiles, chromeNotice: chromeNotice,
        email: email, workspace: organization ?? ""))
  }
  private let clerkSession = ClerkSessionSource()
  private var sessionCoordinator: DesktopSessionCoordinator!
  private var sessionStarted = false
  private var startupComplete = false
  private var authTask: Task<Void, Never>?
  private var permissionEvents: PermissionEvents?
  private var permissionRevision = 0
  private(set) var lastSessionIdentity: DesktopSessionIdentity?
  private var awakeAssertion: IOPMAssertionID = 0
  var didChange: (() -> Void)?
  var permissionsReady: Bool {
    permissions["accessibility"].bool == true && permissions["screenRecording"].bool == true
  }
  private var workspaceReady: Bool {
    sessionCoordinator?.state.canAuthenticateHost == true
      && signedIn && organization != nil && !compatibility.required
  }
  var ready: Bool { workspaceReady && permissionsReady }
  var windowModes: [WindowMode] {
    chatIdentity == nil ? WindowMode.visible(computersAvailable: computersAvailable) : [.logs, .settings]
  }
  func canShow(_ mode: WindowMode) -> Bool {
    guard workspaceReady, destination == .status || destination == .chat else { return false }
    switch mode {
    case .status: return destination == .status && (permissionsReady || computersAvailable)
    // Viewing another computer does not require permission to capture this Mac.
    case .computers: return computersAvailable
    case .logs, .settings: return permissionsReady || chatIdentity != nil
    }
  }
  var online: Bool { ["online", "connecting", "stopping"].contains(runtime.status) }
  var canReconnect: Bool {
    startupComplete && !preparing && ready && (runtime.status == "offline" || runtime.status == "error")
  }
  private var shouldStartHost: Bool {
    canReconnect && !busy && !sessionCoordinator.requiresReconnect
  }
  var accessState: RemoteDeviceAccessState? { online ? runtime.accessState : nil }
  var accessPhase: RemoteDeviceAccessPhase { accessState?.phase(at: accessNow) ?? .off }
  var logEntries: [CommandLogEntry] {
    let entries = CommandLogEntry.buildTimeline(remoteEntries: remoteActivityEntries)
    guard let clearedBefore = logsClearedBefore else { return entries }
    return entries.filter { $0.status == .running || $0.startedAt >= clearedBefore }
  }
  var statusLabel: String {
    [
      "offline": String(localized: "Offline"), "online": String(localized: "Online"),
      "connecting": String(localized: "Connecting…"),
      "stopping": String(localized: "Disconnecting…"), "disabled": String(localized: "Disabled"),
      "error": String(localized: "Connection error"),
    ][runtime.status] ?? runtime.status
  }

  init(
    configuration: DesktopConfiguration, profile: DesktopProfile,
    send: @escaping @MainActor @Sendable (DesktopEvent) -> Void
  ) throws {
    self.configuration = configuration
    self.profile = profile
    guard
      let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
        as? String,
      !version.isEmpty
    else { throw DesktopFailure("invalid_configuration", "Desktop bundle metadata is missing") }
    self.version = version
    preferences = try Preferences(directory: profile.directory)
    compatibility = DesktopCompatibility(
      version: version,
      minimumSupportedVersion: preferences.string("desktopMinimumSupportedVersion"),
      rejected: preferences.bool("desktopUpdateRequired")
        && preferences.string("desktopRejectedVersion") == version)
    keepAwake = preferences.bool("keepAwakeEnabled")
    logsSidebarWidth = CGFloat(LogsLayout.persistedSidebarWidth(from: preferences))
    logsDetailHeight = CGFloat(LogsLayout.persistedDetailHeight(from: preferences))
    var previewCredential: String?
    if configuration.isDevelopmentPreview {
      previewCredential = ProcessInfo.processInfo.environment["OKOU_PREVIEW_API_BYPASS"]
      unsetenv("OKOU_PREVIEW_API_BYPASS")
    }
    let node = NodeProcessManager(
      helpersDirectory: Self.helpersDirectoryURL, apiURL: configuration.apiURL,
      appVersion: version, hostTicketKeys: previewCredential?.isEmpty == false)
    chromeNode = node
    chat = DesktopChat(
      previewCredential: previewCredential, usePreviewGateway: configuration.isDevelopmentPreview,
      send: send)
    approvalPopup = DesktopApprovalPopup(
      previewCredential: previewCredential, usePreviewGateway: configuration.isDevelopmentPreview,
      send: send)
    api = APIClient(
      baseURL: configuration.apiURL, version: version, previewCredential: previewCredential)
    let installationId = try preferences.installationId
    let remoteUpdate: (@MainActor @Sendable () -> Void)?
    if Bundle.main.object(forInfoDictionaryKey: "OkouUpdatesEnabled") as? Bool == true {
      remoteUpdate = { [weak self] in self?.requestRemoteUpdate?() }
    } else {
      remoteUpdate = nil
    }
    host = HostRuntime(
      api: api, node: node, installationId: installationId, hostName: deviceName,
      version: version,
      enableWorkspaceIndexing: true,
      enableRemoteAccessSync: true,
      requestUpdate: remoteUpdate,
      tokenProvider: { [weak self] forceRefresh in
        guard let self else { throw CancellationError() }
        return try await self.sessionToken(forceRefresh: forceRefresh)
      },
      onChange: { [weak self] state in
        guard let self else { return }
        let newlyRejected = state.updateRequired && !self.runtime.updateRequired
        let authorityChanged = state.authorityFailure != self.runtime.authorityFailure
        let onlineChanged = (state.status == "online") != (self.runtime.status == "online")
        let accessChanged =
          state.accessState != self.runtime.accessState || state.status != self.runtime.status
        if let id = state.deviceId, let key = self.localConnectionKey,
          self.preferences.string(key) != id
        {
          try? self.preferences.set(key, .string(id))
        }
        self.runtime = state
        if onlineChanged && self.chromeAvailable { self.updateChromeConnection() }
        if accessChanged {
          self.accessError = nil
          self.accessNow = Date()
          self.scheduleAccessTick()
        }
        if authorityChanged, let failure = state.authorityFailure {
          self.sessionCoordinator?.authorityRejected(failure)
        }
        if newlyRejected {
          self.compatibilityRevision += 1
          self.compatibility.reject(minimum: state.minimumSupportedVersion)
          self.persistCompatibility()
          self.beginRequiredUpgrade()
        }
        self.didChange?()
      })
    sessionCoordinator = DesktopSessionCoordinator(
      source: clerkSession, api: api,
      stopHost: { [weak self] in await self?.host.stop() },
      onChange: { [weak self] state in
        guard let self else { return }
        let identityChanged = self.lastSessionIdentity != state.identity
        if identityChanged || state.webChatIdentity == nil { self.chat.stop() }
        let lostComputers = self.computersAvailable && !state.computersAvailable
        self.computersAvailable = state.computersAvailable
        self.approvalPopupAvailable = state.approvalPopupAvailable
        if identityChanged || lostComputers || !state.canAuthenticateHost {
          self.computers.reset()
          if self.windowMode == .computers { self.windowMode = .status }
        }
        self.lastSessionIdentity = state.identity
        self.preparing = !self.startupComplete || state.preparing
        self.signedIn = state.signedIn
        self.email = state.email
        self.organizationID = state.identity?.organizationId
        self.organization = state.organizationName
        self.configureChrome(available: state.chromeAvailable && state.signedIn)
        self.syncApprovalUpdates(for: state, identityChanged: identityChanged)
        self.error = state.error
        if state.updateRequired {
          self.compatibilityRevision += 1
          self.compatibility.reject(minimum: state.minimumSupportedVersion)
          self.persistCompatibility()
          self.beginRequiredUpgrade()
        }
        self.didChange?()
        let recheck = self.startupComplete && identityChanged && self.signedIn
        if recheck || (!self.preparing && !self.busy) {
          Task {
            if recheck { await self.refreshPermissions() }
            if !self.busy { await self.startHostIfSupported() }
          }
        }
      })
    approvalPopup.onChange = { [weak self] in
      self?.didChange?()
    }
    approvalPopup.onOpenThread = { [weak self] threadId in
      self?.openThread(id: threadId)
    }
  }
  // Outside Contents/MacOS, so bundled CLI helpers do not adopt this app's Dock identity.
  static var helpersDirectoryURL: URL {
    Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers")
  }
  static var agentDesktopURL: URL {
    helpersDirectoryURL.appendingPathComponent("agent-desktop")
  }
  static var agentDesktopHelperURL: URL {
    helpersDirectoryURL.appendingPathComponent("agent-desktop-macos-helper")
  }
  static func configureAuthentication(
    _ configuration: DesktopConfiguration, profile: DesktopProfile
  ) {
    Clerk.configure(
      publishableKey: configuration.clerkPublishableKey,
      options: .init(
        keychainConfig: .init(
          service: profile.keychainService, accessGroup: profile.keychainAccessGroup)))
  }
  func start() {
    applyKeepAwake()
    remoteActivityWatcher.refresh()
    permissionEvents = PermissionEvents { [weak self] in
      guard let self, self.startupComplete, self.signedIn else { return }
      Task { await self.refreshPermissions() }
    }
    authTask = Task {
      let alreadyRequired = compatibility.required
      await checkCompatibility()
      if alreadyRequired && compatibility.required { beginRequiredUpgrade() }
      Self.configureAuthentication(configuration, profile: profile)
      sessionStarted = true
      await sessionCoordinator.start()
      guard !Task.isCancelled else { return }
      await refreshPermissions()
      guard !Task.isCancelled else { return }
      startupComplete = true
      preparing = sessionCoordinator.state.preparing
      didChange?()
      if ready { Task { await startHostIfSupported() } }
    }
  }
  func checkCompatibility() async {
    if let task = compatibilityTask {
      await task.value
      return
    }
    let task = Task { @MainActor in
      compatibilityChecking = true
      defer { compatibilityChecking = false }
      do {
        let revision = compatibilityRevision
        let response = try await api.request(ApiRoutes.desktopCompatibility, timeout: 10)
        try Task.checkCancellation()
        guard compatibilityRevision == revision else { return }
        let wasRequired = compatibility.required
        try compatibility.apply(response)
        persistCompatibility()
        if compatibility.required && !wasRequired { beginRequiredUpgrade() }
      } catch is CancellationError { return } catch {
        // A failed check must never unlock a previously rejected installation.
        if compatibility.required { upgradePhase = .failed(error.localizedDescription) }
      }
      didChange?()
    }
    compatibilityTask = task
    await task.value
    compatibilityTask = nil
  }
  private func persistCompatibility() {
    do {
      try preferences.set([
        "desktopMinimumSupportedVersion": compatibility.minimumSupportedVersion.map(
          JSONValue.string) ?? .null,
        "desktopUpdateRequired": .bool(compatibility.rejected),
        "desktopRejectedVersion": compatibility.rejected ? .string(version) : .null,
      ])
    } catch { self.error = error.localizedDescription }
  }
  private func beginRequiredUpgrade() {
    guard compatibility.required else { return }
    chat.stop()
    stopApprovalUpdates()
    computers.reset()
    if drainTask == nil { drainTask = Task { await host.stop() } }
    upgradePhase = .checking
    showWorkspaces = false
    dismissSignInSheet()
    requestRequiredUpdate?()
    didChange?()
  }
  func startHostIfSupported() async {
    guard shouldStartHost else { return }
    await checkCompatibility()
    guard shouldStartHost else { return }
    await drainTask?.value
    drainTask = nil
    guard shouldStartHost else { return }
    await host.start()
  }
  func retryRequiredUpgrade() {
    Task {
      await checkCompatibility()
      if compatibility.required { beginRequiredUpgrade() }
    }
  }
  func drainForUpgrade() async {
    upgradePhase = .draining
    await drainTask?.value
    await host.stop()
  }
  func waitForUpdateWindow() async -> Bool { await host.waitForUpdateWindow() }
  func stopForUpdate() async { await host.stop() }
  func downloadLatest() {
    let route = ApiRoutes.desktopProductDmgDownload(
      product: ApiConstants.desktopUpdateLineOkou, channel: "stable", platform: "darwin",
      arch: "arm64")
    do {
      let url = try APIClient.url(for: route, baseURL: configuration.apiURL)
      NSWorkspace.shared.open(url)
    } catch { self.error = error.localizedDescription }
  }
  private func sessionToken(forceRefresh: Bool) async throws -> String {
    try await sessionCoordinator.token(forceRefresh: forceRefresh)
  }
  var computerClient: ComputerClient? {
    guard canShow(.computers), let identity = lastSessionIdentity else { return nil }
    return ComputerClient(
      api: api, version: version, helper: Self.helpersDirectoryURL.appendingPathComponent("okou-node"),
      token: { [weak self] refresh in
        guard let self, self.lastSessionIdentity == identity, self.canShow(.computers) else {
          throw CancellationError()
        }
        let token = try await self.sessionToken(forceRefresh: refresh)
        try Task.checkCancellation()
        guard self.lastSessionIdentity == identity, self.canShow(.computers) else {
          throw CancellationError()
        }
        return token
      },
      reverify: { try await ClerkSessionSource.reverifyAccess(for: identity) },
      onAccess: { [weak inventory = computers.inventory] id in inventory?.recordAccess(to: id) })
  }
  func synchronizeSession() async {
    guard sessionStarted else { return }
    // On wake, reflect grants that expired during sleep before waiting for the network.
    accessNow = Date()
    scheduleAccessTick()
    didChange?()
    await sessionCoordinator.synchronize()
    await host.refreshAccessState()
  }
  func setAccess(_ option: ServiceAccessOption) {
    guard !accessUpdating else { return }
    accessUpdating = true
    accessError = nil
    didChange?()
    Task {
      defer {
        self.accessUpdating = false
        self.didChange?()
      }
      do {
        let identity = self.sessionCoordinator.state.identity
        _ = try await self.host.updateAccess(option) {
          self.showAccessWindow?()
          try await ClerkSessionSource.reverifyAccess(for: identity)
        }
        self.accessNow = Date()
        self.scheduleAccessTick()
      } catch is CancellationError {
        return
      } catch {
        self.accessError = error.localizedDescription
      }
    }
  }
  private func scheduleAccessTick() {
    accessTickerTask?.cancel()
    accessTickerTask = nil
    guard let delay = accessState?.nextRefreshDelay(at: accessNow) else { return }
    accessTickerTask = Task { [weak self] in
      do { try await Task.sleep(for: .seconds(delay)) } catch { return }
      guard let self, !Task.isCancelled else { return }
      self.accessNow = Date()
      self.didChange?()
      self.scheduleAccessTick()
    }
  }
  func retryConnection() {
    perform {
      await self.sessionCoordinator.synchronize(refreshSource: !self.clerkSession.snapshot.loaded)
    }
  }
  func signIn(appleInBrowser: Bool = false) {
    guard destination == .signIn, !compatibility.required else { return }
    perform {
      self.signingIn = true
      defer { self.signingIn = false }
      try await self.sessionCoordinator.transition {
        guard self.startupComplete, !self.compatibility.required else { return }
        if appleInBrowser {
          // Developer ID builds lack the entitlement for Clerk's native Apple button.
          _ = try await Clerk.shared.auth.startHostedAuth(prefersEphemeralWebBrowserSession: true)
        } else {
          // Clerk may publish an active session before its post-auth steps finish.
          // Wait for the sheet to close before verifying or presenting a workspace.
          await withCheckedContinuation { continuation in
            self.signInDismissal = continuation
            self.showSignInSheet = true
          }
        }
      }
      guard self.startupComplete, !self.compatibility.required else { return }
      if self.organizationID == nil && self.signedIn {
        self.loadWorkspaces()
        if self.organizations.count == 1, let only = self.organizations.first {
          try await self.activateWorkspace(only.id)
        } else { self.showWorkspaces = true }
      }
    }
  }
  func dismissSignInSheet() {
    showSignInSheet = false
    signInDismissal?.resume()
    signInDismissal = nil
  }
  func openOkou(onOpened: () -> Void) {
    if NSWorkspace.shared.open(configuration.platformUrl) {
      onOpened()
    } else {
      error = String(localized: "Couldn’t open Okou. Check your default browser and try again.")
    }
  }
  func openChat(
    settings: Bool,
    onRequest: @escaping (DesktopChatRequest) -> Void,
    onOpened: @escaping () -> Void, onFailure: @escaping () -> Void
  ) {
    guard let identity = chatIdentity else { return }
    chat.open(
      identity: identity, destination: configuration.platformUrl, session: sessionCoordinator,
      preferences: preferences, settings: settings, onRequest: onRequest,
      onOpened: onOpened, onFailure: onFailure)
  }
  func signOut() {
    chat.stop()
    stopApprovalUpdates()
    try? preferences.setChatSession(nil)
    computers.reset()
    perform {
      self.showWorkspaces = false
      self.organizations = []
      try await self.sessionCoordinator.transition {
        var remoteError: Error?
        do { try await Clerk.shared.auth.signOut() } catch { remoteError = error }
        try await Clerk.clearAllKeychainItemsAndWait()
        if let remoteError { throw remoteError }
      }
    }
  }
  func switchWorkspace() {
    guard !busy else { return }
    chat.stop()
    stopApprovalUpdates()
    computers.reset()
    error = nil
    loadWorkspaces()
    showWorkspaces = true
  }
  private func loadWorkspaces() {
    organizations = (Clerk.shared.user?.organizationMemberships ?? []).map {
      ($0.organization.id, $0.organization.name)
    }
  }
  func chooseWorkspace(_ id: String) {
    perform { try await self.activateWorkspace(id) }
  }
  func switchChatWorkspace(to id: String, owner: DesktopSessionIdentity) {
    perform {
      // The embedded session can see a newly joined workspace before the native SDK does.
      if !self.isMember(of: id) { try await self.clerkSession.refresh() }
      guard self.chatIdentity == owner, self.clerkSession.snapshot.identity == owner,
        self.isMember(of: id)
      else { throw DesktopFailure("workspace_unavailable", "This workspace is no longer available.") }
      self.chat.stop()
      self.stopApprovalUpdates()
      self.computers.reset()
      try await self.activateWorkspace(id, from: owner)
    }
  }
  private func isMember(of id: String) -> Bool {
    (Clerk.shared.user?.organizationMemberships ?? []).contains { $0.organization.id == id }
  }
  private func activateWorkspace(_ id: String, from owner: DesktopSessionIdentity? = nil) async throws {
    guard let session = Clerk.shared.session?.id else {
      throw DesktopFailure("unauthenticated", "Sign in before selecting a workspace")
    }
    try await sessionCoordinator.transition {
      if let owner {
        guard self.clerkSession.snapshot.identity == owner, self.isMember(of: id)
        else { throw CancellationError() }
      }
      try await Clerk.shared.auth.setActive(sessionId: session, organizationId: id)
    }
    showWorkspaces = false
  }
  func reconnect() {
    guard canReconnect, let identity = lastSessionIdentity else { return }
    perform {
      await self.sessionCoordinator.synchronize()
      await self.refreshPermissions()
      // The host may have recovered while the session and permissions were checked.
      guard self.canReconnect, self.lastSessionIdentity == identity else { return }
      await self.sessionCoordinator.prepareForReconnect()
    }
  }
  func refreshPermissions() async {
    guard permissionEvents != nil else {
      error = "Could not observe macOS privacy changes. Restart Okou to enable remote access."
      return
    }
    permissionRevision += 1
    let revision = permissionRevision
    let value = await permissionsProvider.state()
    guard !Task.isCancelled, revision == permissionRevision else { return }
    guard permissions != value else { return }
    let wasReady = permissionsReady
    permissions = value
    await host.updatePermissions(value)
    didChange?()
    if wasReady && !permissionsReady {
      if chatIdentity == nil {
        if windowMode == .logs || windowMode == .settings { setWindowMode(.status) }
        computers.reset()
      }
      await host.stop()
    } else if permissionsReady && !preparing && !busy {
      Task { await startHostIfSupported() }
    }
  }
  func requestPermission(screenRecording: Bool) {
    let key = screenRecording ? "screenRecording" : "accessibility"
    let alreadyPrompted = !promptedPermissions.insert(key).inserted
    perform {
      await self.permissionsProvider.request(screenRecording: screenRecording)
      await self.refreshPermissions()
      let granted = self.permissions[key].bool == true
      if !granted && alreadyPrompted {
        self.openPermissionSettings(screenRecording ? "ScreenCapture" : "Accessibility")
      }
    }
  }
  func openPermissionSettings(_ pane: String) {
    if let url = URL(
      string: "x-apple.systempreferences:com.apple.preference.security?Privacy_\(pane)")
    {
      NSWorkspace.shared.open(url)
    }
  }
  func setKeepAwake(_ enabled: Bool) {
    do {
      try preferences.set("keepAwakeEnabled", .bool(enabled))
      keepAwake = enabled
      applyKeepAwake()
      didChange?()
    } catch { self.error = error.localizedDescription }
  }
  private func configureChrome(available: Bool) {
    let enabled = available && chromeRegistration != nil
    if chromeAvailable != enabled {
      chromeAvailable = enabled
      updateChromeConnection()
    }
  }

  private func updateChromeConnection() {
    chromeConnectionTask?.cancel()
    if !chromeProfiles.isEmpty { chromeProfiles = [] }
    if chromeNotice != nil { chromeNotice = nil }
    let registration = chromeAvailable && runtime.status == "online" ? chromeRegistration : nil
    chromeConnectionTask = Task { [weak self, chromeNode] in
      guard let updates = await chromeNode.configureChrome(registration) else { return }
      for await status in updates {
        guard let self, !Task.isCancelled else { return }
        if self.chromeProfiles != status.profiles {
          self.chromeProfiles = status.profiles
          self.didChange?()
        }
        if self.chromeNotice != status.notice {
          self.chromeNotice = status.notice
          self.didChange?()
        }
      }
    }
  }

  func showChromeFolder() {
    do {
      try revealChromeExtension()
      chromeNotice = nil
    } catch {
      chromeNotice = error.localizedDescription
    }
    didChange?()
  }

  func revealChromeExtension() throws {
    guard chromeAvailable, ready, runtime.status == "online", let registration = chromeRegistration else {
      throw DesktopFailure("chrome_unavailable", "Reconnect this Mac to use Chrome.")
    }
    let directory = Bundle.main.bundleURL.appendingPathComponent("Contents/Resources/ChromeExtension")
    let manifest = directory.appendingPathComponent("manifest.json")
    guard FileManager.default.isReadableFile(atPath: manifest.path) else {
      throw DesktopFailure("missing_extension", "The bundled Chrome extension is missing. Reinstall Okou Desktop.")
    }
    try registration.install()
    NSWorkspace.shared.activateFileViewerSelecting([directory])
  }

  func manageChrome(_ profile: ChromeProfile, name: String? = nil) {
    guard chromeAvailable else { return }
    Task { await chromeNode.manageChrome(profile: profile.id, name: name) }
  }

  func setWindowMode(_ mode: WindowMode) {
    guard windowMode != mode, mode == .status || canShow(mode) else { return }
    windowMode = mode
    if mode == .logs { remoteActivityWatcher.refresh() }
    didChange?()
  }
  func setLogsSidebarWidth(_ width: CGFloat) {
    let sanitized = CGFloat(LogsLayout.clampedSidebarWidth(Double(width), containerWidth: 0))
    if logsSidebarWidth != sanitized {
      logsSidebarWidth = sanitized
    }
    try? preferences.set(LogsLayout.sidebarWidthKey, .number(Double(sanitized)))
  }
  func setLogsDetailHeight(_ height: CGFloat) {
    let sanitized = CGFloat(LogsLayout.clampedDetailHeight(Double(height), containerHeight: 0))
    if logsDetailHeight != sanitized {
      logsDetailHeight = sanitized
    }
    try? preferences.set(LogsLayout.detailHeightKey, .number(Double(sanitized)))
  }
  func clearLogEntries() {
    logsClearedBefore = Date()
  }
  private func syncApprovalUpdates(for state: DesktopSessionState, identityChanged: Bool) {
    let enabled = state.canAuthenticateHost && state.approvalPopupAvailable && !compatibility.required
    guard enabled, let identity = state.identity, let orgId = identity.organizationId else {
      stopApprovalUpdates()
      return
    }
    if identityChanged || approvalUpdatesOwner != identity {
      stopApprovalUpdates()
    }
    guard approvalUpdates == nil else { return }
    approvalUpdatesOwner = identity
    approvalUpdates = ApprovalUpdates(
      user: identity.userId,
      org: orgId,
      api: api,
      tokenProvider: { [weak self] forceRefresh in
        guard let self else { throw CancellationError() }
        return try await self.sessionToken(forceRefresh: forceRefresh)
      },
      onCreated: { [weak self] approval in
        guard let self, self.lastSessionIdentity == identity, self.approvalPopupAvailable else {
          return
        }
        self.approvalPopup.enqueue(
          approval,
          identity: identity,
          destinationOrigin: self.configuration.platformUrl,
          session: self.sessionCoordinator,
          preferences: self.preferences,
          chatReady: { [weak self] in self?.chat.ready == true })
      },
      onResolved: { [weak self] actionId in
        self?.approvalPopup.resolve(actionId: actionId)
      })
  }

  private func stopApprovalUpdates() {
    approvalUpdates?.stop()
    approvalUpdates = nil
    approvalUpdatesOwner = nil
    approvalPopup.stop()
  }

  func receiveApproval(_ value: String) {
    approvalPopup.receive(value)
  }

  func reopenPendingApproval() {
    guard approvalPopupAvailable, let identity = lastSessionIdentity else { return }
    approvalPopup.reopenPending(
      identity: identity,
      destinationOrigin: configuration.platformUrl,
      session: sessionCoordinator,
      preferences: preferences,
      chatReady: { [weak self] in self?.chat.ready == true })
  }

  func openThread(id: String) {
    let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return }
    if chatIdentity != nil {
      chat.showThread(trimmed)
      return
    }
    let url = configuration.platformUrl
      .appendingPathComponent("chats")
      .appendingPathComponent(trimmed)
    NSWorkspace.shared.open(url)
  }
  func stopRemoteProcess(pid: Int32) {
    guard logEntries.contains(where: { $0.status == .running && $0.stoppablePID == pid }) else {
      return
    }
    _ = Darwin.kill(pid, SIGTERM)
    remoteActivityWatcher.refresh()
  }
  func revealLogFile(at path: String) {
    let url = URL(fileURLWithPath: path)
    guard FileManager.default.fileExists(atPath: url.path) else { return }
    NSWorkspace.shared.activateFileViewerSelecting([url])
  }
  private func applyKeepAwake() {
    if awakeAssertion != 0 {
      IOPMAssertionRelease(awakeAssertion)
      awakeAssertion = 0
    }
    if keepAwake {
      let result = IOPMAssertionCreateWithName(
        kIOPMAssertionTypePreventUserIdleDisplaySleep as CFString,
        IOPMAssertionLevel(kIOPMAssertionLevelOn), "Okou Computer Use" as CFString, &awakeAssertion)
      if result != kIOReturnSuccess { error = "Unable to keep this Mac awake" }
    }
  }
  func shutdown() async {
    chat.stop()
    stopApprovalUpdates()
    computers.reset()
    compatibilityTask?.cancel()
    authTask?.cancel()
    chromeConnectionTask?.cancel()
    startupComplete = false
    dismissSignInSheet()
    permissionRevision += 1
    permissionEvents?.stop()
    permissionEvents = nil
    accessTickerTask?.cancel()
    accessTickerTask = nil
    remoteActivityWatcher.stop()
    await host.stop()
    await sessionCoordinator.stop()
    if awakeAssertion != 0 {
      IOPMAssertionRelease(awakeAssertion)
      awakeAssertion = 0
    }
  }
  private func perform(_ work: @escaping @MainActor () async throws -> Void) {
    guard !busy else { return }
    busy = true
    error = nil
    didChange?()
    Task {
      defer {
        busy = false
        didChange?()
        Task { await self.startHostIfSupported() }
      }
      do { try await work() } catch { self.error = error.localizedDescription }
    }
  }
}

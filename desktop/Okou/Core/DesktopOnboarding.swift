import Foundation
import Observation

/// One verified Desktop identity owns the setup and any pending device authorization.
@MainActor @Observable
public final class DesktopOnboarding {
  public enum SubscriptionStatus { case checking, connect, reconnect, connected }

  public let providers: [SetupSubscription]
  /// The sheet stays open during startup and when the user can retry an expired sign-in.
  public private(set) var signInProvider: SetupSubscription?
  public private(set) var signIn: SetupSignIn?
  public private(set) var error: String?
  public private(set) var folder: URL?
  public private(set) var projectError: String?
  public private(set) var importing = false
  public private(set) var finished = false
  private var destination: URL?
  private var importedHost: String?
  public var imported: Bool { destination != nil && importedHost == currentHost() }
  public var busy: Bool { operation != nil }

  private let client: DesktopOnboardingClient
  private let preferences: Preferences
  private let owner: DesktopSessionIdentity
  private let platform: URL
  private let currentHost: @MainActor () -> String?
  private let open: @MainActor (URL) -> Bool
  private var accounts: [PersonalSubscriptions.SubscriptionsElement]?
  private var operation: Task<Void, Never>?
  private var expired = false
  private var projectID = UUID().uuidString.lowercased()
  private var eventID = UUID().uuidString.lowercased()

  public init?(
    preferences: Preferences, owner: DesktopSessionIdentity, googleAvailable: Bool,
    api: APIClient, platform: URL,
    token: @escaping @MainActor @Sendable (Bool) async throws -> String,
    currentHost: @escaping @MainActor () -> String?, open: @escaping @MainActor (URL) -> Bool
  ) {
    guard let org = owner.organizationId, !preferences.bool("connectionGuideShown") else {
      return nil
    }
    self.owner = owner
    self.preferences = preferences
    self.platform = platform
    self.client = DesktopOnboardingClient(api: api) { force in try await token(force) }
    self.open = open
    self.currentHost = currentHost
    providers = googleAvailable ? [.codex, .claude, .google] : [.codex, .claude]
    // macOS can require a relaunch after Screen Recording is granted.
    if let saved = preferences.object("desktopSetup"),
      saved["userId"]?.string == owner.userId, saved["orgId"]?.string == org,
      let project = saved["project"]?.string, let event = saved["event"]?.string
    {
      projectID = project
      eventID = event
      folder = saved["path"]?.string.map { URL(fileURLWithPath: $0, isDirectory: true) }
    }
  }

  public func status(_ provider: SetupSubscription) -> SubscriptionStatus {
    guard let accounts else { return .checking }
    let matches = accounts.filter { $0.type == provider.accountType }
    if matches.contains(where: { !$0.needsReconnect }) { return .connected }
    return matches.isEmpty ? .connect : .reconnect
  }

  public func refreshSubscriptions() {
    guard signInProvider == nil else { return }
    run { self.accounts = try await self.client.subscriptions() }
  }

  public func connect(_ provider: SetupSubscription) {
    guard !busy, !expired, !finished, let accounts, providers.contains(provider),
      status(provider) != .connected, signIn == nil,
      signInProvider == nil || signInProvider == provider
    else { return }
    let reconnect = accounts.first { $0.type == provider.accountType && $0.needsReconnect }
    signInProvider = provider
    run {
      let session = try await self.client.start(provider, reconnect: reconnect?.id)
      self.signIn = session
      guard let interval = session.interval else { return }
      // A failed poll ends this code's lifetime. Retrying prepares a fresh session.
      defer { if !Task.isCancelled { self.signIn = nil } }
      while ContinuousClock.now < session.expires {
        try await Task.sleep(until: min(.now + interval, session.expires), clock: .continuous)
        if ContinuousClock.now >= session.expires { break }
        switch try await self.client.complete(session) {
        case .pending(let message):
          self.error = message
        case .complete:
          try await self.confirm(session)
          return
        }
      }
      self.expireSignIn()
    }
  }

  @discardableResult
  public func openApprovalPage() -> Bool {
    guard let signIn else { return false }
    guard ContinuousClock.now < signIn.expires else {
      expireSignIn()
      return false
    }
    let opened = open(signIn.url)
    error = opened ? nil : String(localized: "Couldn’t open your browser. Try again.")
    return opened
  }

  public func submit(_ authorizationCode: String) {
    let code = authorizationCode.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !busy, let signIn, signIn.provider != .codex, !code.isEmpty else { return }
    guard ContinuousClock.now < signIn.expires else {
      expireSignIn()
      return
    }
    if signIn.provider == .google, let problem = signIn.googleCallbackError(code) {
      error = problem
      return
    }
    run {
      do {
        if case .complete = try await self.client.complete(signIn, code: code) {
          try await self.confirm(signIn)
        }
      } catch let failure as DesktopFailure
        where failure.code == "ANTIGRAVITY_DEVICE_AUTH_SESSION_ENDED"
      {
        self.expireSignIn()
      }
    }
  }

  private func confirm(_ session: SetupSignIn) async throws {
    error = nil
    signIn = nil
    signInProvider = nil
    accounts = nil
    accounts = try await client.subscriptions()
    if status(session.provider) != .connected {
      error = String(localized: "Couldn’t confirm the subscription.")
    }
  }

  private func expireSignIn() {
    signIn = nil
    error = String(localized: "Sign-in expired. Connect again.")
  }

  public func cancelSignIn() {
    guard signInProvider != nil else { return }
    operation?.cancel()
    operation = nil
    signInProvider = nil
    let session = signIn
    self.signIn = nil
    run {
      if let session { try await self.client.cancel(session) }
      self.accounts = try await self.client.subscriptions()
    }
  }

  public func selectFolder(_ selection: URL?) {
    guard !expired, !finished, !importing, let org = owner.organizationId else { return }
    if let selection {
      let path = selection.path
      guard selection.isFileURL, path != "/", path.utf16.count <= 1024,
        path == path.trimmingCharacters(in: .whitespacesAndNewlines),
        !path.contains(where: { $0.isNewline }), selection.lastPathComponent.utf16.count <= 120,
        !selection.lastPathComponent.trimmingCharacters(in: .whitespaces).isEmpty
      else {
        projectError = String(localized: "Choose a project folder with a shorter, valid name.")
        return
      }
    }
    let project = selection == folder ? projectID : UUID().uuidString.lowercased()
    let event = selection == folder ? eventID : UUID().uuidString.lowercased()
    do {
      let saved: JSONValue =
        selection.map {
          .object([
            "userId": .string(owner.userId), "orgId": .string(org), "path": .string($0.path),
            "project": .string(project), "event": .string(event),
          ])
        } ?? .null
      try preferences.set("desktopSetup", saved)
      projectID = project
      eventID = event
      folder = selection
      destination = nil
      importedHost = nil
      projectError = nil
    } catch { projectError = error.localizedDescription }
  }

  /// Resolve the local binding only after the host is registered and online.
  public func importProject() async {
    guard !expired, !finished, !importing, !imported, let folder, let host = currentHost()
    else { return }
    projectError = nil
    importing = true
    defer { importing = false }
    do {
      guard try folder.resourceValues(forKeys: [.isDirectoryKey]).isDirectory == true else {
        projectError = String(localized: "Folder unavailable. Choose another folder.")
        return
      }
      let id = try await client.project(
        host: host, folder: folder, projectID: projectID, eventID: eventID)
      guard !expired, !Task.isCancelled, currentHost() == host else { return }
      destination = platform.appendingPathComponent("projects").appendingPathComponent(id)
      importedHost = host
    } catch {
      if !expired && !Task.isCancelled { projectError = error.localizedDescription }
    }
  }

  public func openOkou() {
    guard !expired, !finished, currentHost() != nil, folder == nil || imported else { return }
    guard open(destination ?? platform) else {
      projectError = String(
        localized: "Couldn’t open Okou. Check your default browser and try again.")
      return
    }
    do {
      try preferences.set(["desktopSetup": .null, "connectionGuideShown": .bool(true)])
      finished = true
      projectError = nil
    } catch { projectError = error.localizedDescription }
  }

  public func stop() {
    expired = true
    operation?.cancel()
    operation = nil
    signInProvider = nil
    signIn = nil
  }

  private func run(_ action: @escaping @MainActor () async throws -> Void) {
    guard operation == nil, !expired, !finished else { return }
    error = nil
    operation = Task {
      defer { if !Task.isCancelled { operation = nil } }
      do { try await action() } catch {
        if !Task.isCancelled { self.error = error.localizedDescription }
      }
    }
  }
}

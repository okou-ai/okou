import Foundation
import Observation

/// One verified Desktop identity owns the setup and any pending device authorization.
@MainActor @Observable
public final class DesktopOnboarding {
  public enum Step { case subscription, project, permissions }

  public let providers: [SetupSubscription]
  public private(set) var step: Step = .subscription
  public private(set) var signIn: SetupSignIn?
  public private(set) var error: String?
  public private(set) var folder: URL?
  public private(set) var finished = false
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
      step = .permissions
    }
  }

  public var subscriptionsLoaded: Bool { accounts != nil }
  public var hasSubscription: Bool { providers.contains { connected($0) } }

  public func connected(_ provider: SetupSubscription) -> Bool {
    accounts?.contains { $0.type == provider.accountType && !$0.needsReconnect } == true
  }

  public func refreshSubscriptions() {
    guard step == .subscription, signIn == nil else { return }
    run { self.accounts = try await self.client.subscriptions() }
  }

  public func connect(_ provider: SetupSubscription) {
    guard step == .subscription, let accounts, providers.contains(provider),
      !connected(provider), signIn == nil
    else { return }
    let reconnect = accounts.first { $0.type == provider.accountType && $0.needsReconnect }
    run {
      let session = try await self.client.start(provider, reconnect: reconnect?.id)
      self.signIn = session
      self.reopenSignIn()
      guard let interval = session.interval else { return }
      while ContinuousClock.now < session.expires {
        try await Task.sleep(until: min(.now + interval, session.expires), clock: .continuous)
        if ContinuousClock.now >= session.expires { break }
        if try await self.client.complete(session) {
          try await self.confirm(session)
          return
        }
      }
      self.expireSignIn()
    }
  }

  public func reopenSignIn() {
    guard let signIn else { return }
    guard ContinuousClock.now < signIn.expires else {
      expireSignIn()
      return
    }
    error = open(signIn.url) ? nil : String(localized: "Couldn’t open your browser. Try again.")
  }

  public func submit(_ authorizationCode: String) {
    let code = authorizationCode.trimmingCharacters(in: .whitespacesAndNewlines)
    guard let signIn, signIn.provider != .codex, !code.isEmpty else { return }
    guard ContinuousClock.now < signIn.expires else {
      expireSignIn()
      return
    }
    run {
      if try await self.client.complete(signIn, code: code) {
        try await self.confirm(signIn)
      }
    }
  }

  private func confirm(_ session: SetupSignIn) async throws {
    signIn = nil
    accounts = nil
    accounts = try await client.subscriptions()
    if !connected(session.provider) {
      error = String(localized: "Couldn’t confirm the subscription.")
    }
  }

  private func expireSignIn() {
    signIn = nil
    error = String(localized: "Sign-in expired. Connect again.")
  }

  public func cancelSignIn() {
    guard let signIn else { return }
    operation?.cancel()
    operation = nil
    self.signIn = nil
    run {
      try await self.client.cancel(signIn)
      self.accounts = try await self.client.subscriptions()
    }
  }

  public func chooseProject() {
    guard step == .subscription, signIn == nil, !expired, !busy || accounts == nil else { return }
    // A slow initial read must not block the optional step.
    operation?.cancel()
    operation = nil
    error = nil
    step = .project
  }

  public func back() {
    guard !busy, signIn == nil, !expired else { return }
    error = nil
    if step == .permissions {
      do { try preferences.set("desktopSetup", .null) } catch {
        self.error = error.localizedDescription
        return
      }
      step = .project
    } else {
      step = .subscription
      refreshSubscriptions()
    }
  }

  public func selectFolder(_ selection: URL?) {
    guard step == .project, !busy, !expired, let org = owner.organizationId else { return }
    if let selection {
      let path = selection.path
      guard selection.isFileURL, path != "/", path.utf16.count <= 1024,
        path == path.trimmingCharacters(in: .whitespacesAndNewlines),
        !path.contains(where: { $0.isNewline }), selection.lastPathComponent.utf16.count <= 120,
        !selection.lastPathComponent.trimmingCharacters(in: .whitespaces).isEmpty
      else {
        error = String(localized: "Choose a project folder with a shorter, valid name.")
        return
      }
    }
    if folder != selection {
      projectID = UUID().uuidString.lowercased()
      eventID = UUID().uuidString.lowercased()
    }
    do {
      try preferences.set(
        "desktopSetup",
        .object([
          "userId": .string(owner.userId), "orgId": .string(org),
          "path": selection.map { .string($0.path) } ?? .null,
          "project": .string(projectID), "event": .string(eventID),
        ]))
      folder = selection
      error = nil
      step = .permissions
    } catch { self.error = error.localizedDescription }
  }

  public func openOkou() {
    guard step == .permissions, let host = currentHost() else { return }
    run {
      var destination = self.platform
      if let folder = self.folder {
        guard (try? folder.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true else {
          self.error = String(localized: "Folder unavailable. Go back and choose another folder.")
          return
        }
        let id = try await self.client.project(
          host: host, folder: folder, projectID: self.projectID, eventID: self.eventID)
        guard self.currentHost() == host else { return }
        destination = destination.appendingPathComponent("projects").appendingPathComponent(id)
      }
      guard self.open(destination) else {
        self.error = String(
          localized: "Couldn’t open Okou. Check your default browser and try again.")
        return
      }
      try self.preferences.set(["desktopSetup": .null, "connectionGuideShown": .bool(true)])
      self.finished = true
    }
  }

  public func stop() {
    expired = true
    operation?.cancel()
    operation = nil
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

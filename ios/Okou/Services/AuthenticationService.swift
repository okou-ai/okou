import ChatData
import ClerkKit
import CryptoKit
import Foundation
import Observation

@MainActor
@Observable
final class AuthenticationService {
  typealias Workspace = WorkspacePresentation

  let clerk: Clerk?
  private(set) var presentation: IdentityPresentation?
  private let presentationDirectory: URL?
  private var isRestoringSession = true
  private var clientRefreshGeneration = 0
  private var clientRefreshTask: ClientRefresh?
  private var resolvedWorkspaceIdentity: WorkspaceIdentity?
  private var workspaceSwitch: WorkspaceSwitch?
  private(set) var membershipResources: AccountMembershipResources?
  private var membershipRefresh: (id: UUID, task: Task<Void, Never>)?
  var currentMemberships: AccountMembershipResources? {
    guard let resources = membershipResources, resources.sessionID == clerk?.session?.id,
      resources.userID == userID
    else { return nil }
    return resources
  }

  var workspaces: [Workspace] { currentMemberships?.confirmed ?? [] }

  // Outcome of identity/workspace resolution, including activation, not a read phase.
  private(set) var errorMessage: String?
  private var refreshGeneration = 0

  private struct ClientRefresh {
    let id: UUID
    let identity: Task<Result<Void, Error>, Never>
    let task: Task<Void, Never>
  }

  private struct WorkspaceSwitch {
    let id: UUID
    let sessionID: String
    let userID: String
  }

  private struct WorkspaceIdentity: Equatable {
    let sessionID: String
    let userID: String
    let status: Session.SessionStatus
    let workspaceID: String?
  }

  private var workspaceIdentity: WorkspaceIdentity? {
    guard let session = clerk?.session, let userID,
      session.status == .active || session.tasks?.first == .chooseOrganization
    else { return nil }
    return WorkspaceIdentity(
      sessionID: session.id, userID: userID, status: session.status,
      workspaceID: session.lastActiveOrganizationId)
  }

  var isLoading: Bool {
    if isRestoringSession { return true }
    // A refreshed active session can enter its workspace while the switcher's
    // membership list loads. Missing organizations still require resolution.
    guard let identity = workspaceIdentity,
      isAuthenticated || identity.status == .pending
    else { return false }
    return resolvedWorkspaceIdentity != identity && errorMessage == nil
  }

  var isSwitchingWorkspace: Bool {
    guard let workspaceSwitch else { return false }
    return workspaceSwitch.sessionID == clerk?.session?.id && workspaceSwitch.userID == userID
  }

  init(clerk: Clerk, presentationDirectory: URL? = nil) {
    self.clerk = clerk
    self.presentationDirectory = presentationDirectory
  }

  init(publishableKey: String? = nil) {
    presentationDirectory = nil
    let key =
      (publishableKey ?? Bundle.main.object(forInfoDictionaryKey: "ClerkPublishableKey") as? String
      ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    guard key.hasPrefix("pk_live_") || key.hasPrefix("pk_test_") else {
      clerk = nil
      isRestoringSession = false
      errorMessage = AuthenticationError.notConfigured.localizedDescription
      return
    }
    clerk = Clerk.configure(
      publishableKey: key,
      options: .init(telemetryEnabled: false, keychainConfig: PushConfiguration.keychain()))
  }

  var isAuthenticated: Bool {
    clerk?.isAuthFlowComplete == true
  }

  var userID: String? {
    clerk?.user?.id
  }

  var firstName: String? {
    clerk?.user?.firstName
  }

  struct Profile: Equatable {
    let name: String?
    let email: String?
    let imageURL: URL?
    let hasImage: Bool
  }

  var profile: Profile? {
    guard let user = clerk?.user else { return nil }
    let name = [user.firstName, user.lastName].compactMap { $0 }.joined(separator: " ")
    return Profile(
      name: name.isEmpty ? nil : name, email: user.primaryEmailAddress?.emailAddress,
      imageURL: URL(string: user.imageUrl), hasImage: user.hasImage)
  }

  func workspacePresentation(_ id: String, in memberships: [Workspace]?) -> Workspace? {
    if let workspace = memberships?.first(where: { $0.id == id }) {
      return workspace
    }
    if presentation?.userID == userID, let workspace = presentation?.workspace(id) {
      return workspace
    }
    let membership = clerk?.user?.organizationMemberships?.first { $0.organization.id == id }
    guard let organization = membership?.organization else { return nil }
    return Workspace(
      id: organization.id, name: organization.name,
      imageURL: URL(string: organization.imageUrl), hasImage: organization.hasImage)
  }

  func preparePresentation() async {
    guard let clerk, let userID, let workspaceID = presentationWorkspaceID else { return }
    let scope = presentationScopeID
    if presentation?.userID != userID {
      let previous = presentation
      presentation = IdentityPresentation(
        userID: userID,
        cache: IdentityPresentationCache(
          environment: clerk.publishableKey, userID: userID, directory: presentationDirectory),
        workspaces: (clerk.user?.organizationMemberships ?? []).map {
          Workspace(
            id: $0.organization.id, name: $0.organization.name,
            imageURL: URL(string: $0.organization.imageUrl), hasImage: $0.organization.hasImage)
        })
      await previous?.close(removeFiles: false)
    }
    guard let presentation, presentation.userID == userID, presentationScopeID == scope
    else { return }
    if let workspaces = currentMemberships?.confirmed {
      await presentation.replaceWorkspaces(workspaces, activeID: workspaceID)
    }
    guard presentationScopeID == scope, !Task.isCancelled else { return }
    await presentation.restore(
      workspaceID: workspaceID, profileURL: profile?.imageURL,
      hasProfileImage: profile?.hasImage ?? false)
  }

  /// A restored SDK session can present its own local cache before network verification.
  /// This does not authorize requests; accessToken waits for the refreshed identity.
  var presentationWorkspaceID: String? {
    presentationWorkspaceID(in: currentMemberships?.confirmed)
  }

  func presentationWorkspaceID(in memberships: [Workspace]?) -> String? {
    guard isAuthenticated, let identity = workspaceIdentity, let id = identity.workspaceID
    else { return nil }
    if let memberships, !memberships.contains(where: { $0.id == id }) {
      return nil
    }
    return id
  }

  var activeWorkspaceID: String? {
    guard !isSwitchingWorkspace, let identity = workspaceIdentity,
      resolvedWorkspaceIdentity == identity
    else { return nil }
    return presentationWorkspaceID
  }

  var presentationScopeID: String? {
    presentationScopeID(in: currentMemberships?.confirmed)
  }

  func presentationScopeID(in memberships: [Workspace]?) -> String? {
    guard let userID, let sessionID = clerk?.session?.id,
      let presentationWorkspaceID = presentationWorkspaceID(in: memberships)
    else {
      return nil
    }
    return "\(userID):\(sessionID):\(presentationWorkspaceID)"
  }

  /// Changes on account, session, or workspace changes; a workspace store owns one scope.
  var scopeID: String? {
    guard let userID, let sessionID = clerk?.session?.id, let activeWorkspaceID else { return nil }
    return "\(userID):\(sessionID):\(activeWorkspaceID)"
  }

  var needsWorkspaceSelection: Bool {
    guard !isLoading, let session = clerk?.session, clerk?.user != nil else { return false }
    if session.status == .pending {
      return session.tasks?.first == .chooseOrganization
    }
    return session.status == .active && activeWorkspaceID == nil
  }

  /// Own this long-lived subscription with the app's root `.task`.
  func start() async {
    guard let clerk else { return }
    defer {
      clientRefreshTask?.identity.cancel()
      clientRefreshTask?.task.cancel()
      clientRefreshTask = nil
      retireMemberships()
    }
    let events = clerk.auth.events
    await withTaskCancellationHandler {
      await withDiscardingTaskGroup { group in
        group.addTask { await self.refresh() }
        for await event in events {
          guard !Task.isCancelled else { break }
          switch event {
          case .sessionChanged(let oldSession, let newSession):
            guard
              oldSession?.id != newSession?.id
                || oldSession?.user?.id != newSession?.user?.id
                || oldSession?.status != newSession?.status
                || oldSession?.lastActiveOrganizationId != newSession?.lastActiveOrganizationId
            else { continue }
            if oldSession?.id != newSession?.id || oldSession?.user?.id != newSession?.user?.id {
              retireMemberships()
            }
            // A delayed membership response must not block sign-out or a newer identity.
            if workspaceIdentity != resolvedWorkspaceIdentity {
              group.addTask { await self.refreshWorkspaces() }
            }
          case .signedOut, .accountDeleted:
            await clearWorkspaces()
          default:
            break
          }
        }
        group.cancelAll()
      }
    } onCancel: {
      Task { @MainActor [weak self] in
        self?.clientRefreshTask?.identity.cancel()
        self?.clientRefreshTask?.task.cancel()
        self?.retireMemberships()
      }
    }
  }

  func refresh() async {
    guard clerk != nil, !Task.isCancelled else { return }
    _ = beginClientRefresh()
    await clientRefreshTask?.task.value
  }

  private func beginClientRefresh() -> Task<Result<Void, Error>, Never> {
    if let clientRefreshTask { return clientRefreshTask.identity }
    let id = UUID()
    let identity = Task { await self.restoreSession() }
    let task = Task {
      defer { if clientRefreshTask?.id == id { clientRefreshTask = nil } }
      guard case .success = await identity.value, !Task.isCancelled else { return }
      await refreshWorkspaces()
    }
    clientRefreshTask = ClientRefresh(id: id, identity: identity, task: task)
    return identity
  }

  private func restoreSession() async -> Result<Void, Error> {
    guard let clerk else { return .failure(AuthenticationError.notConfigured) }
    clientRefreshGeneration += 1
    let generation = clientRefreshGeneration
    let startingIdentity = workspaceIdentity
    // Keep a mounted verification/OAuth flow alive during foreground refresh.
    if clerk.environment == nil { isRestoringSession = true }
    errorMessage = nil
    defer {
      if generation == clientRefreshGeneration { isRestoringSession = false }
    }
    do {
      if clerk.environment == nil {
        try await clerk.refreshEnvironment()
      }
      try Task.checkCancellation()
      guard generation == clientRefreshGeneration else { return .failure(CancellationError()) }
      try await clerk.refreshClient()
      try Task.checkCancellation()
      guard generation == clientRefreshGeneration else { return .failure(CancellationError()) }
      if isAuthenticated, let identity = workspaceIdentity, identity.workspaceID != nil {
        resolvedWorkspaceIdentity = identity
        isRestoringSession = false
      }
      return .success(())
    } catch is CancellationError {
      return .failure(CancellationError())
    } catch {
      guard generation == clientRefreshGeneration, startingIdentity == workspaceIdentity else {
        return .failure(error)
      }
      errorMessage = error.localizedDescription
      return .failure(error)
    }
  }

  func refreshWorkspaces() async {
    guard !Task.isCancelled else { return }
    guard let clerk, let user = clerk.user, let session = clerk.session else {
      await clearWorkspaces()
      return
    }
    guard workspaceIdentity != nil else {
      retireMemberships()
      return
    }
    if membershipResources?.sessionID != session.id || membershipResources?.userID != user.id {
      retireMemberships()
      errorMessage = nil
      membershipResources = makeMembershipResources(clerk: clerk, user: user, session: session)
    }
    guard let resources = membershipResources else { return }
    if let membershipRefresh {
      await membershipRefresh.task.value
      return
    }
    refreshGeneration += 1
    let generation = refreshGeneration
    do {
      let startingWorkspaceID = clerk.session?.lastActiveOrganizationId
      let read = try resources.refresh()
      let id = UUID()
      let task = Task { @MainActor [weak self] in
        guard let self else { return }
        defer { if membershipRefresh?.id == id { membershipRefresh = nil } }
        do {
          var pending = read
          var workspaceAtRead = startingWorkspaceID
          while true {
            let result = try await pending.value
            try Task.checkCancellation()
            guard generation == refreshGeneration, membershipResources === resources,
              clerk.session?.id == session.id, clerk.user?.id == user.id,
              workspaceIdentity != nil
            else { return }
            let activeID = clerk.session?.lastActiveOrganizationId
            if let activeID, activeID != workspaceAtRead,
              !result.contains(where: { $0.id == activeID })
            {
              // This list began before a newer SDK-confirmed choice. Recheck it
              // before a stale single-workspace result can choose for the user.
              workspaceAtRead = activeID
              pending = try resources.refresh()
              continue
            }
            try resources.confirm(result)
            errorMessage = nil
            try await resolveWorkspace(resources, clerk: clerk, user: user, session: session)
            guard !Task.isCancelled, generation == refreshGeneration,
              clerk.session?.id == session.id, clerk.user?.id == user.id
            else { return }
            resolvedWorkspaceIdentity = workspaceIdentity
            if presentation != nil { await preparePresentation() }
            return
          }
        } catch is CancellationError {
          return
        } catch {
          guard !Task.isCancelled, generation == refreshGeneration,
            membershipResources === resources,
            clerk.session?.id == session.id, clerk.user?.id == user.id
          else { return }
          errorMessage = error.localizedDescription
        }
      }
      membershipRefresh = (id, task)
      // A cancelled UI waiter does not own this account's shared read or activation.
      await task.value
    } catch is CancellationError {
      return
    } catch {
      guard !Task.isCancelled, generation == refreshGeneration else { return }
      errorMessage = error.localizedDescription
    }
  }

  private func makeMembershipResources(clerk: Clerk, user: User, session: Session)
    -> AccountMembershipResources
  {
    let sessionID = session.id
    let userID = user.id
    return AccountMembershipResources(
      sessionID: sessionID, userID: userID,
      read: {
        var memberships: [OrganizationMembership] = []
        var page = 1
        while true {
          try Task.checkCancellation()
          guard clerk.session?.id == sessionID, clerk.user?.id == userID else {
            throw CancellationError()
          }
          let response = try await user.getOrganizationMemberships(page: page, pageSize: 100)
          try Task.checkCancellation()
          guard clerk.session?.id == sessionID, clerk.user?.id == userID else {
            throw CancellationError()
          }
          memberships.append(contentsOf: response.data)
          if response.data.isEmpty || memberships.count >= response.totalCount { break }
          page += 1
        }
        return memberships.map {
          Workspace(
            id: $0.organization.id, name: $0.organization.name,
            imageURL: URL(string: $0.organization.imageUrl), hasImage: $0.organization.hasImage)
        }
      }, didFail: { [weak self] error in self?.errorMessage = error.localizedDescription })
  }

  /// Account/session replacement and root-subscription teardown retire original SDK I/O.
  private func retireMemberships() {
    refreshGeneration += 1
    membershipRefresh?.task.cancel()
    membershipRefresh = nil
    membershipResources?.close()
    membershipResources = nil
  }

  func switchWorkspace(_ workspaceID: String) async throws {
    guard let clerk, let session = clerk.session, let userID = clerk.user?.id else {
      throw AuthenticationError.signedOut
    }
    // A notification can target another workspace before its switcher list arrives.
    if currentMemberships?.confirmed == nil {
      await refresh()
      try Task.checkCancellation()
      guard clerk.session?.id == session.id, clerk.user?.id == userID else {
        throw AuthenticationError.workspaceChanged
      }
    }
    guard !isSwitchingWorkspace else { throw AuthenticationError.workspaceChanged }
    guard workspaces.contains(where: { $0.id == workspaceID })
    else {
      throw AuthenticationError.workspaceUnavailable
    }
    if activeWorkspaceID == workspaceID { return }
    let switchID = UUID()
    workspaceSwitch = WorkspaceSwitch(id: switchID, sessionID: session.id, userID: userID)
    defer {
      if workspaceSwitch?.id == switchID { workspaceSwitch = nil }
    }
    do {
      try await clerk.auth.setActive(sessionId: session.id, organizationId: workspaceID)
      try Task.checkCancellation()
      guard workspaceSwitch?.id == switchID,
        clerk.session?.id == session.id,
        clerk.user?.id == userID,
        clerk.session?.lastActiveOrganizationId == workspaceID,
        workspaces.contains(where: { $0.id == workspaceID })
      else { throw AuthenticationError.workspaceChanged }
      resolvedWorkspaceIdentity = workspaceIdentity
      errorMessage = nil
    } catch {
      if workspaceSwitch?.id == switchID,
        clerk.session?.id == session.id, clerk.user?.id == userID,
        !(error is CancellationError)
      {
        errorMessage = error.localizedDescription
      }
      throw error
    }
  }

  func accessToken(workspaceID: String, scopeID expectedScopeID: String? = nil) async throws
    -> String
  {
    guard let clerk, isAuthenticated, let session = clerk.session, let userID = clerk.user?.id
    else {
      throw AuthenticationError.signedOut
    }
    guard !isSwitchingWorkspace, presentationWorkspaceID == workspaceID,
      expectedScopeID == nil || expectedScopeID == presentationScopeID
    else { throw AuthenticationError.workspaceChanged }
    let presentedScope = presentationScopeID
    if resolvedWorkspaceIdentity != workspaceIdentity {
      let result = await beginClientRefresh().value
      try Task.checkCancellation()
      try result.get()
    }
    guard activeWorkspaceID == workspaceID,
      presentedScope == presentationScopeID,
      expectedScopeID == nil || expectedScopeID == scopeID,
      clerk.session?.id == session.id, clerk.user?.id == userID
    else { throw AuthenticationError.workspaceChanged }
    let startingScope = scopeID
    let token = try await session.getToken()
    try Task.checkCancellation()
    guard clerk.session?.id == session.id,
      clerk.user?.id == userID,
      activeWorkspaceID == workspaceID,
      scopeID == startingScope
    else { throw AuthenticationError.workspaceChanged }
    guard let token, !token.isEmpty else { throw AuthenticationError.signedOut }
    return token
  }

  func accessToken() async throws -> String {
    guard let activeWorkspaceID else { throw AuthenticationError.workspaceUnavailable }
    return try await accessToken(workspaceID: activeWorkspaceID)
  }

  func signOut() async throws {
    guard let clerk else { throw AuthenticationError.notConfigured }
    try await clerk.auth.signOut()
    await clearWorkspaces()
    errorMessage = nil
  }

  func handleURL(_ url: URL) async {
    guard let clerk else { return }
    do {
      try await clerk.handle(url)
    } catch is CancellationError {
      return
    } catch {
      errorMessage = error.localizedDescription
    }
  }

  private func clearWorkspaces() async {
    let previous = presentation
    presentation = nil
    clientRefreshTask?.identity.cancel()
    clientRefreshTask?.task.cancel()
    clientRefreshTask = nil
    retireMemberships()
    clientRefreshGeneration += 1
    isRestoringSession = false
    resolvedWorkspaceIdentity = nil
    workspaceSwitch = nil
    await previous?.close(removeFiles: true)
  }
}

extension AuthenticationService {
  private func resolveWorkspace(
    _ resources: AccountMembershipResources, clerk: Clerk, user: User, session: Session
  ) async throws {
    let startingID = clerk.session?.lastActiveOrganizationId
    guard
      let destination = try await resources.setup.destination(
        clerk: clerk, user: user, session: session, memberships: workspaces)
    else { return }
    try Task.checkCancellation()
    guard membershipResources === resources else { throw CancellationError() }
    if !workspaces.contains(where: { $0.id == destination }) {
      // Creation and invitation acceptance return an ID before our membership list includes it.
      let confirmed = try await resources.refresh().value
      try Task.checkCancellation()
      guard membershipResources === resources, clerk.session?.id == session.id,
        clerk.user?.id == user.id
      else { throw CancellationError() }
      try resources.confirm(confirmed)
    }
    guard clerk.session?.id == session.id, clerk.user?.id == user.id,
      clerk.session?.lastActiveOrganizationId == startingID
    else { throw CancellationError() }
    try await switchWorkspace(destination)
    resources.setup.didActivate(destination)
  }

  func acceptInvitation(_ invitation: UserOrganizationInvitation) async throws {
    guard let resources = membershipResources, let clerk, let user = clerk.user,
      let session = clerk.session, session.id == resources.sessionID, user.id == resources.userID
    else { throw AuthenticationError.workspaceChanged }
    try await resources.setup.accept(invitation, clerk: clerk, user: user, session: session)
    try Task.checkCancellation()
    guard membershipResources === resources else { throw CancellationError() }
    if let membershipRefresh { await membershipRefresh.task.value }
    guard membershipResources === resources, !Task.isCancelled else { return }
    await refreshWorkspaces()
  }
}

/// Owned by one account's membership resources. Activation always goes through verified memberships.
@MainActor @Observable
final class FirstWorkspaceSetup {
  private(set) var invitations: [UserOrganizationInvitation] = []
  private(set) var acceptingInvitation = false
  private var pendingWorkspaceID: String?

  func destination(
    clerk: Clerk, user: User, session: Session, memberships: [WorkspacePresentation]
  ) async throws -> String? {
    let activeID = clerk.session?.lastActiveOrganizationId
    if let activeID, memberships.contains(where: { $0.id == activeID }) {
      pendingWorkspaceID = nil
      invitations = []
      return nil
    }
    if let pendingWorkspaceID { return pendingWorkspaceID }
    // A removed active workspace can fall back to another confirmed membership.
    // Only an account with no active selection can trigger first-workspace creation.
    if activeID != nil { return memberships.count == 1 ? memberships.first?.id : nil }

    var pending: [UserOrganizationInvitation] = []
    var page = 1
    while true {
      try checkIdentity(clerk, user: user, session: session)
      let response = try await user.getOrganizationInvitations(
        page: page, pageSize: 100, status: ["pending"])
      try checkIdentity(clerk, user: user, session: session)
      pending.append(contentsOf: response.data)
      if response.data.isEmpty || pending.count >= response.totalCount { break }
      page += 1
    }
    guard clerk.session?.lastActiveOrganizationId == nil else { return nil }
    invitations = pending
    guard pending.isEmpty, !acceptingInvitation else { return nil }
    if let pendingWorkspaceID { return pendingWorkspaceID }
    if !memberships.isEmpty { return memberships.count == 1 ? memberships.first?.id : nil }
    guard user.createOrganizationEnabled else { return nil }
    // Clerk enforces unique slugs when enabled. Racing devices use the same first-workspace key.
    let slug: String?
    if clerk.environment?.organizationSettings.slug.disabled == false {
      let digest = SHA256.hash(data: Data(user.id.utf8))
      slug = "workspace-" + digest.prefix(12).map { String(format: "%02x", $0) }.joined()
    } else {
      slug = nil
    }
    let organization = try await clerk.organizations.create(
      name: String(localized: "My Workspace"), slug: slug)
    try checkIdentity(clerk, user: user, session: session)
    pendingWorkspaceID = organization.id
    return organization.id
  }

  func didActivate(_ workspaceID: String) {
    if pendingWorkspaceID == workspaceID { pendingWorkspaceID = nil }
  }

  func accept(_ invitation: UserOrganizationInvitation, clerk: Clerk, user: User, session: Session)
    async throws
  {
    try checkIdentity(clerk, user: user, session: session)
    guard !acceptingInvitation, invitations.contains(where: { $0.id == invitation.id }) else {
      throw AuthenticationError.workspaceChanged
    }
    acceptingInvitation = true
    defer { acceptingInvitation = false }
    let accepted = try await invitation.accept()
    try checkIdentity(clerk, user: user, session: session)
    pendingWorkspaceID = accepted.publicOrganizationData.id
    invitations.removeAll { $0.id == invitation.id }
  }

  private func checkIdentity(_ clerk: Clerk, user: User, session: Session) throws {
    try Task.checkCancellation()
    guard clerk.user?.id == user.id, clerk.session?.id == session.id else {
      throw CancellationError()
    }
  }
}

/// One challenge per workspace client, including concurrent batch approvals.
@MainActor
final class SessionReverification {
  private var active: Task<Void, Error>?

  func verify(_ authentication: AuthenticationService, scope: String) async throws {
    try Task.checkCancellation()
    guard authentication.scopeID == scope, let session = authentication.clerk?.session else {
      throw AuthenticationError.workspaceChanged
    }
    if let active {
      try await active.value
    } else if !session.checkAuthorization(reverification: .strict) {
      let task = Task {
        try await self.challenge(session)
        guard authentication.scopeID == scope else { throw AuthenticationError.workspaceChanged }
        guard try await session.getToken(.init(skipCache: true)) != nil else {
          throw AuthenticationError.signedOut
        }
      }
      active = task
      defer { active = nil }
      try await withTaskCancellationHandler {
        try await task.value
      } onCancel: {
        task.cancel()
      }
    }
    try Task.checkCancellation()
    guard authentication.scopeID == scope else { throw AuthenticationError.workspaceChanged }
  }

  private func challenge(_ session: Session) async throws {
    let verification = try await session.startVerification(
      level: session.user?.twoFactorEnabled == true ? .secondFactor : .firstFactor)
    let result: SessionVerification
    switch verification.status {
    case .needsFirstFactor:
      let factors = verification.supportedFirstFactors ?? []
      if let email = factors.first(where: { $0.strategy == .emailCode })?.emailAddressId {
        try await session.sendEmailCode(emailAddressId: email)
        let code = try await input(String(localized: "Check your email"))
        result = try await session.verifyWithEmailCode(code: code)
      } else if let phone = factors.first(where: { $0.strategy == .phoneCode })?.phoneNumberId {
        try await session.sendPhoneCode(phoneNumberId: phone)
        let code = try await input(String(localized: "SMS verification code"))
        result = try await session.verifyWithPhoneCode(code: code)
      } else {
        throw AuthenticationError.verificationUnavailable
      }
    case .needsSecondFactor:
      let factors = verification.supportedSecondFactors ?? []
      if factors.contains(where: { $0.strategy == .totp }) {
        let code = try await input(String(localized: "Authenticator app code"))
        result = try await session.verifyWithTOTP(code: code)
      } else if let phone = factors.first(where: { $0.strategy == .phoneCode })?.phoneNumberId {
        try await session.sendMfaPhoneCode(phoneNumberId: phone)
        let code = try await input(String(localized: "SMS verification code"))
        result = try await session.verifyWithMfaPhoneCode(code: code)
      } else {
        throw AuthenticationError.verificationUnavailable
      }
    case .complete: return
    default: throw AuthenticationError.verificationUnavailable
    }
    guard result.status == .complete else { throw AuthenticationError.verificationUnavailable }
  }
}

import ChatDataTestSupport
import ClerkKit
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class AuthenticationScopeTests: XCTestCase {
  func testTokenQueuedBehindRestorationCannotFollowAnIdentityChange() async throws {
    for signingOut in [true, false] {
      let (provider, service) = try await session()
      let old = try XCTUnwrap(service.presentationScopeID)
      let reads = provider.clientReads
      await reads.hold()
      let refresh = try await refreshUntilRequest(service, at: reads)
      let token = Task.immediate {
        try await service.accessToken(workspaceID: "org_one", scopeID: old)
      }
      defer {
        token.cancel()
        await reads.releaseAll()
        _ = await token.result
      }
      if signingOut {
        try await service.signOut()
        XCTAssertNil(service.presentationScopeID)
      } else {
        provider.replaceAccount()
      }
      await reads.releaseAll()
      await refresh.task.value
      switch await token.result {
      case .success: XCTFail("A request from a retired identity obtained a credential")
      case .failure(let error):
        if !signingOut { XCTAssertEqual(error as? AuthenticationError, .workspaceChanged) }
      }
      if signingOut {
        XCTAssertNil(service.scopeID)
      } else {
        XCTAssertNotEqual(service.presentationScopeID, old)
        try await assertToken(service)
      }
    }
  }

  func testSigningOutRejectsOldTokensAfterALateMembershipResponse() async throws {
    let (provider, authentication) = try await session()
    await authentication.refresh()
    let scope = try XCTUnwrap(authentication.scopeID)
    await provider.memberships.hold()
    let refresh = try await refreshUntilRequest(authentication, at: provider.memberships)
    try await authentication.signOut()
    await provider.memberships.releaseAll()
    await refresh.task.value
    await assertRejected(authentication, workspace: "org_one", scope: scope)
    XCTAssertNil(authentication.scopeID)
  }

  func testRestoredHomeScopeIsStableWhileRequestsWaitForIdentityButNotMemberships() async throws {
    let (provider, authentication) = try await session()
    let presentation = try XCTUnwrap(authentication.presentationScopeID)
    XCTAssertEqual(authentication.presentationWorkspaceID, "org_one")
    XCTAssertNil(authentication.scopeID)
    await provider.clientReads.hold()
    await provider.memberships.hold()
    let refresh = try await refreshUntilRequest(authentication, at: provider.clientReads)
    let authorized = expectation(description: "Scoped request resumes after identity verification")
    let token = Task.immediate {
      let value = try await authentication.accessToken(
        workspaceID: "org_one", scopeID: presentation)
      authorized.fulfill()
      return value
    }
    addTeardownBlock {
      token.cancel()
      await provider.clientReads.releaseAll()
      await provider.memberships.releaseAll()
      _ = try? await token.value
    }
    XCTAssertNil(authentication.scopeID)
    XCTAssertEqual(authentication.presentationScopeID, presentation)
    await provider.clientReads.releaseAll()
    await fulfillment(of: [authorized], timeout: 3)
    let value = try await token.value
    XCTAssertFalse(value.isEmpty)
    XCTAssertEqual(authentication.scopeID, presentation)
    XCTAssertEqual(authentication.presentationScopeID, presentation)
    await provider.memberships.releaseAll()
    await refresh.task.value
  }

  func testFailedSessionRefreshCannotAuthorizeTheCachedIdentityAndCanRetry() async throws {
    let (provider, authentication) = try await session()
    let presentation = try XCTUnwrap(authentication.presentationScopeID)
    provider.identityOverride.withLock {
      $0 = { request in
        guard request.url?.path == "/v1/client" else { return nil }
        return ChatHTTPResponse(
          status: 400,
          body: #"{"errors":[{"code":"fixture_unavailable","message":"Session unavailable"}]}"#)
      }
    }
    await authentication.refresh()
    XCTAssertFalse(authentication.isLoading)
    XCTAssertNil(authentication.scopeID)
    XCTAssertEqual(authentication.presentationScopeID, presentation)
    XCTAssertNotNil(authentication.errorMessage)
    provider.state.withLock { $0.failMemberships = true }
    await authentication.refreshWorkspaces()
    XCTAssertNil(authentication.scopeID)
    provider.identityOverride.withLock { $0 = nil }
    provider.state.withLock { $0.failMemberships = false }
    await authentication.refresh()
    try await assertToken(authentication)
    XCTAssertEqual(authentication.scopeID, presentation)
  }

  func testRevokedSessionRemovesTheRestoredHomeScope() async throws {
    let (provider, authentication) = try await session()
    XCTAssertNotNil(authentication.presentationScopeID)
    provider.state.withLock { $0.signedOut = true }
    await authentication.refresh()
    XCTAssertNil(authentication.presentationScopeID)
    XCTAssertNil(authentication.scopeID)
  }
}

@MainActor
final class AuthenticationMembershipTests: XCTestCase {
  func testSinglePendingWorkspaceMustBeVerifiedAndActivatedBeforeIssuingTokens() async throws {
    let (provider, authentication) = try await session {
      $0.activeWorkspaceID = nil
      $0.pending = true
    }
    await provider.activation.hold()
    let refresh = try await refreshUntilRequest(authentication, at: provider.activation)
    XCTAssertNil(authentication.scopeID)
    XCTAssertNil(authentication.presentationScopeID)
    await provider.activation.releaseAll()
    await refresh.task.value
    XCTAssertEqual(authentication.activeWorkspaceID, "org_one")
    try await assertToken(authentication)
  }

  func testMultipleMembershipsRequireExplicitSelectionAndKeepAValidExistingChoice() async throws {
    let (_, authentication) = try await session {
      $0.activeWorkspaceID = nil
      $0.workspaceIDs = ["org_one", "org_two"]
    }
    await authentication.refresh()
    XCTAssertNil(authentication.scopeID)
    XCTAssertEqual(Set(authentication.workspaces.map(\.id)), ["org_one", "org_two"])
    try await authentication.switchWorkspace("org_two")
    let scope = try XCTUnwrap(authentication.scopeID)
    try await assertToken(authentication)
    await authentication.refresh()
    XCTAssertEqual(authentication.scopeID, scope)
    try await assertToken(authentication)
  }

  func testFailedMembershipOrActivationCanRetryWithoutGrantingAnUnverifiedScope() async throws {
    for activation in [false, true] {
      let (provider, authentication) = try await session {
        $0.activeWorkspaceID = nil
        $0.pending = true
        $0.failMemberships = !activation
        $0.failActivation = activation
      }
      await authentication.refresh()
      XCTAssertNil(authentication.scopeID)
      XCTAssertNotNil(authentication.errorMessage)
      provider.state.withLock {
        $0.failMemberships = false
        $0.failActivation = false
      }
      await authentication.refresh()
      try await assertToken(authentication)
    }
  }

  func testRemovedMembershipRevokesTheOldScopeBeforeAnotherWorkspaceIsSelected() async throws {
    let (provider, authentication) = try await session { $0.workspaceIDs = ["org_one", "org_two"] }
    await authentication.refresh()
    let oldScope = try XCTUnwrap(authentication.scopeID)
    provider.state.withLock { $0.workspaceIDs = ["org_two"] }
    await authentication.refresh()
    await assertRejected(authentication, workspace: "org_one", scope: oldScope)
    try await authentication.switchWorkspace("org_two")
    try await assertToken(authentication)
  }

  func testCancelledMembershipVerificationCanRetryWithoutReusingItsOldRead() async throws {
    let (provider, authentication) = try await session()
    await provider.memberships.hold()
    let cancelled = try await refreshUntilRequest(authentication, at: provider.memberships)
    cancelled.task.cancel()
    await provider.memberships.releaseAll()
    await cancelled.task.value
    await authentication.refresh()
    try await assertToken(authentication)
  }

  func testMembershipPaginationPublishesTheCompleteOrderedList() async throws {
    let expected = (0..<205).map { "org_page_\($0)" }
    let (provider, authentication) = try await session {
      $0.activeWorkspaceID = expected[0]
      $0.workspaceIDs = expected
    }
    struct MembershipQuery {
      let offset: String?
      let sessionID: String?
    }
    let queries = Mutex<[MembershipQuery]>([])
    provider.identityOverride.withLock {
      $0 = { request in
        if request.url?.path == "/v1/me/organization_memberships" {
          let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems
          let limit = query?.first { $0.name == "limit" }?.value
          if limit == "100" {
            queries.withLock {
              $0.append(
                MembershipQuery(
                  offset: query?.first { $0.name == "offset" }?.value,
                  sessionID: query?.first { $0.name == "_clerk_session_id" }?.value))
            }
          }
        }
        return nil
      }
    }

    await authentication.refresh()

    XCTAssertEqual(authentication.workspaces.map(\.id), expected)
    XCTAssertEqual(queries.withLock { $0.compactMap(\.offset) }, ["0", "100", "200"])
    XCTAssertTrue(
      queries.withLock {
        $0.allSatisfy { $0.sessionID == provider.state.withLock { $0.sessionID } }
      })
    try await assertToken(authentication)
  }

  func testLateSingleMembershipSnapshotCannotReplaceANewerSDKWorkspaceChoice() async throws {
    let (provider, authentication) = try await session { $0.workspaceIDs = ["org_one", "org_two"] }
    await authentication.refresh()
    provider.state.withLock { $0.workspaceIDs = ["org_one"] }
    await provider.memberships.hold()
    let refresh = try await membershipReadUntilRequest(authentication, provider: provider)
    // The provider re-adds the membership before confirming the user's selection,
    // while its earlier membership response is still pending on the wire.
    provider.state.withLock { $0.workspaceIDs = ["org_one", "org_two"] }
    try await authentication.switchWorkspace("org_two")
    let recheck = expectation(description: "A newer SDK choice gets fresh membership verification")
    let observation = await provider.memberships.observeRequests()
    let request = Mutex<Int?>(nil)
    let observer = Task {
      for await arrival in observation.arrivals {
        request.withLock { $0 = arrival }
        recheck.fulfill()
        return
      }
    }
    addTeardownBlock {
      await provider.memberships.stopObserving(observation.id)
      observer.cancel()
      await observer.value
    }
    await provider.memberships.release(refresh.request)
    await fulfillment(of: [recheck], timeout: 3)
    await provider.memberships.stopObserving(observation.id)
    await observer.value
    let fresh = try XCTUnwrap(
      request.withLock { $0 }, "The old list must not override SDK selection")
    XCTAssertEqual(authentication.activeWorkspaceID, "org_two")
    try await assertToken(authentication)
    await provider.memberships.release(fresh)
    await refresh.task.value

    XCTAssertEqual(authentication.activeWorkspaceID, "org_two")
    XCTAssertEqual(authentication.workspaces.map(\.id), ["org_one", "org_two"])
    try await assertToken(authentication)
  }

  func testSignOutCancelsOriginalMembershipHTTPBeforeItsServerReply() async throws {
    let (provider, authentication) = try await session()
    await authentication.refresh()
    let oldScope = try XCTUnwrap(authentication.scopeID)
    await provider.memberships.hold()
    let refresh = try await membershipReadUntilRequest(authentication, provider: provider)
    let cancelled = expectation(description: "The original SDK membership HTTP disconnects")
    let disconnected = Mutex(false)
    provider.pendingRequestDisconnected.withLock {
      $0 = { request in
        if request.url?.path == "/v1/me/organization_memberships" {
          disconnected.withLock { $0 = true }
          cancelled.fulfill()
        }
      }
    }

    try await authentication.signOut()

    await fulfillment(of: [cancelled], timeout: 3)
    guard disconnected.withLock({ $0 }) else { return }
    await refresh.task.value
    XCTAssertTrue(authentication.workspaces.isEmpty)
    XCTAssertNil(authentication.scopeID)
    await assertRejected(authentication, workspace: "org_one", scope: oldScope)
    await provider.memberships.releaseAll()
  }

  func testReplacementAccountResolvesBeforeRetiredMembershipServerReplies() async throws {
    let (provider, authentication) = try await session()
    await authentication.refresh()
    let oldScope = try XCTUnwrap(authentication.scopeID)
    await provider.memberships.hold()
    let old = try await membershipReadUntilRequest(authentication, provider: provider)
    provider.replaceAccount()
    try await authentication.clerk?.refreshClient()
    let current = try await membershipReadUntilRequest(authentication, provider: provider)
    let settled = expectation(description: "The new account resolves and the retired read ends")
    let completed = Mutex(false)
    let resolution = Task {
      await current.task.value
      await old.task.value
      completed.withLock { $0 = true }
      settled.fulfill()
    }
    addTeardownBlock {
      resolution.cancel()
      await provider.memberships.releaseAll()
      await resolution.value
    }
    await provider.memberships.release(current.request)
    await fulfillment(of: [settled], timeout: 3)
    guard completed.withLock({ $0 }) else { return }
    await resolution.value

    XCTAssertEqual(authentication.workspaces.map(\.id), ["org_two"])
    XCTAssertEqual(authentication.activeWorkspaceID, "org_two")
    await assertRejected(authentication, workspace: "org_one", scope: oldScope)
    try await assertToken(authentication)
    await provider.memberships.releaseAll()
  }
}

@MainActor
extension XCTestCase {
  fileprivate func membershipReadUntilRequest(
    _ authentication: AuthenticationService, provider: AuthenticationHTTPFixture
  ) async throws -> (task: Task<Void, Never>, request: Int) {
    let observation = await provider.memberships.observeRequests()
    let began = expectation(description: "Membership read begins its original SDK HTTP")
    let request = Mutex<Int?>(nil)
    let observer = Task {
      for await arrival in observation.arrivals {
        request.withLock { $0 = arrival }
        began.fulfill()
        return
      }
    }
    let reading = Task {
      await authentication.refreshWorkspaces()
      await provider.memberships.stopObserving(observation.id)
    }
    addTeardownBlock {
      reading.cancel()
      await provider.memberships.releaseAll()
      await reading.value
      await provider.memberships.stopObserving(observation.id)
      observer.cancel()
      await observer.value
    }
    await fulfillment(of: [began], timeout: 3)
    await provider.memberships.stopObserving(observation.id)
    await observer.value
    return (
      reading,
      try XCTUnwrap(request.withLock { $0 }, "Membership read ended before its HTTP request")
    )
  }

  func session(_ configure: (inout AuthenticationHTTPFixture.State) -> Void = { _ in })
    async throws -> (AuthenticationHTTPFixture, AuthenticationService)
  {
    let provider = try AuthenticationHTTPFixture()
    addTeardownBlock { await provider.close() }
    provider.state.withLock { configure(&$0) }
    let authentication = try await provider.authentication()
    addTeardownBlock { @MainActor in
      try await Self.authenticationStep("sign out fixture session") {
        if authentication.clerk?.session != nil { try await authentication.signOut() }
      }
      try await Self.authenticationStep("clear fixture keychain") {
        try await Clerk.clearAllKeychainItemsAndWait()
      }
    }
    return (provider, authentication)
  }

  fileprivate static func authenticationStep<Value>(
    _ name: String, file: StaticString = #filePath, line: UInt = #line,
    operation: @MainActor () async throws -> Value
  ) async throws -> Value {
    do {
      return try await operation()
    } catch {
      XCTFail(
        "Authentication step '\(name)' threw \(error); caller cancelled: \(Task.isCancelled)",
        file: file, line: line)
      throw error
    }
  }

  fileprivate func refreshUntilRequest(
    _ authentication: AuthenticationService, at gate: AuthenticationRequestGate,
    file: StaticString = #filePath, line: UInt = #line
  ) async throws -> (task: Task<Void, Never>, request: Int) {
    let observation = await gate.observeRequests()
    let refresh = Task {
      await authentication.refresh()
      await gate.stopObserving(observation.id)
    }
    addTeardownBlock {
      refresh.cancel()
      await gate.releaseAll()
      await refresh.value
      await gate.stopObserving(observation.id)
    }
    var request: Int?
    for await arrival in observation.arrivals {
      request = arrival
      break
    }
    await gate.stopObserving(observation.id)
    try Task.checkCancellation()
    let observedRequest = try XCTUnwrap(
      request,
      "Refresh completed without the expected fixture request: "
        + (authentication.errorMessage ?? "no authentication error"),
      file: file, line: line)
    return (refresh, observedRequest)
  }

  func assertToken(_ authentication: AuthenticationService) async throws {
    let workspace = try XCTUnwrap(authentication.activeWorkspaceID)
    let scope = try XCTUnwrap(authentication.scopeID)
    let token = try await authentication.accessToken(workspaceID: workspace, scopeID: scope)
    XCTAssertFalse(token.isEmpty)
  }

  fileprivate func assertRejected(
    _ authentication: AuthenticationService, workspace: String, scope: String
  ) async {
    do {
      _ = try await authentication.accessToken(workspaceID: workspace, scopeID: scope)
      XCTFail("An obsolete identity scope must not receive a token")
    } catch { XCTAssertNotNil(error as? AuthenticationError) }
  }
}

extension AuthenticationHTTPFixture {
  fileprivate func replaceAccount() {
    state.withLock {
      $0.userID = "user_replacement_" + UUID().uuidString
      $0.sessionID = "sess_replacement_" + UUID().uuidString
      $0.activeWorkspaceID = "org_two"
      $0.workspaceIDs = ["org_two"]
    }
  }
}

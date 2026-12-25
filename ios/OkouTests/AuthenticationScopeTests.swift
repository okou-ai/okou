import ChatData
import ChatDataTestSupport
import ChatDomain
import ClerkKit
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class WorkspaceIdentityTests: XCTestCase {
  private typealias Provider = AuthenticationHTTPFixture
  private func restored(_ prepare: (inout Provider.State) -> Void = { _ in }) async throws -> (
    Provider, AuthenticationService
  ) {
    let provider = try Provider()
    addTeardownBlock { await provider.close() }
    provider.state.withLock { prepare(&$0) }
    return (provider, try await provider.authentication())
  }

  private func firstLogin(_ prepare: (inout Provider.State) -> Void = { _ in }) async throws -> (
    Provider, AuthenticationService
  ) {
    let (provider, service) = try await restored {
      $0.activeWorkspaceID = nil
      $0.workspaceIDs = []
      $0.pending = true
      prepare(&$0)
    }
    await service.refresh()
    return (provider, service)
  }

  func testCachedIdentityCanDrawTheHomeScreenBeforeItCanAuthorizeARequest() async throws {
    let (provider, service) = try await restored()
    let cached = try XCTUnwrap(service.presentationScopeID)
    XCTAssertNil(service.scopeID)
    let token = try await service.accessToken(workspaceID: "org_one", scopeID: cached)
    XCTAssertEqual(service.scopeID, cached)
    XCTAssertTrue(provider.recognizes("Bearer " + token))
  }

  func testRefreshingARevokedSessionErasesItsHomeAndRequestScope() async throws {
    let (provider, service) = try await restored()
    XCTAssertNotNil(service.presentationScopeID)
    provider.state.withLock { $0.signedOut = true }
    await service.refresh()
    XCTAssertNil(service.presentationScopeID)
    XCTAssertNil(service.scopeID)
    XCTAssertFalse(service.isAuthenticated)
  }

  func testUnknownWorkspaceFromAPushDoesNotChangeTheCurrentSession() async throws {
    let (provider, service) = try await restored()
    do {
      try await service.switchWorkspace("org_foreign")
      XCTFail("Unknown workspace selected")
    } catch AuthenticationError.workspaceUnavailable {}
    XCTAssertEqual(service.activeWorkspaceID, "org_one")
    let switches = await provider.activation.count()
    XCTAssertEqual(switches, 0)
  }

  func testChangingWorkspacesInvalidatesRequestsEvenIfTheyUseTheNewWorkspaceName() async throws {
    let (_, service) = try await restored { $0.workspaceIDs = ["org_one", "org_two"] }
    await service.refresh()
    let old = try XCTUnwrap(service.scopeID)
    try await service.switchWorkspace("org_two")
    XCTAssertEqual(service.activeWorkspaceID, "org_two")
    do {
      _ = try await service.accessToken(workspaceID: "org_two", scopeID: old)
      XCTFail("Previous session scope still accepted")
    } catch AuthenticationError.workspaceChanged {}
  }

  func testWorkspaceSwitchBlocksBothDestinationsUntilTheServerConfirms() async throws {
    let (provider, service) = try await restored { $0.workspaceIDs = ["org_one", "org_two"] }
    await service.refresh()
    let gate = provider.activation
    await gate.hold()
    let events = await gate.observeRequests()
    let submitted = expectation(description: "Workspace choice received")
    let watcher = Task {
      for await _ in events.arrivals {
        submitted.fulfill()
        return
      }
    }
    let change = Task { try await service.switchWorkspace("org_two") }
    let result = await XCTWaiter.fulfillment(of: [submitted], timeout: 3)
    XCTAssertEqual(result, .completed)
    XCTAssertTrue(service.isSwitchingWorkspace)
    XCTAssertNil(service.scopeID)
    XCTAssertNil(service.activeWorkspaceID)
    await gate.releaseAll()
    await gate.stopObserving(events.id)
    await watcher.value
    try await change.value
    XCTAssertEqual(service.activeWorkspaceID, "org_two")
  }

  func testSignOutClearsMembershipsAndRejectsAFormerlyValidScope() async throws {
    let (_, service) = try await restored()
    await service.refresh()
    let scope = try XCTUnwrap(service.scopeID)
    try await service.signOut()
    XCTAssertTrue(service.workspaces.isEmpty)
    XCTAssertNil(service.scopeID)
    do {
      _ = try await service.accessToken(workspaceID: "org_one", scopeID: scope)
      XCTFail("Signed-out token was issued")
    } catch AuthenticationError.signedOut {}
  }

  func testLossOfMembershipMovesToTheOnlyConfirmedAlternative() async throws {
    let (provider, service) = try await restored()
    await service.refresh()
    let old = try XCTUnwrap(service.scopeID)
    provider.state.withLock { $0.workspaceIDs = ["org_two"] }
    await service.refreshWorkspaces()
    XCTAssertEqual(service.activeWorkspaceID, "org_two")
    XCTAssertNotEqual(service.scopeID, old)
    XCTAssertEqual(service.workspaces.map(\.id), ["org_two"])
  }

  func testAmbiguousMembershipAfterRemovalRequiresAnExplicitChoice() async throws {
    let (provider, service) = try await restored()
    await service.refresh()
    provider.state.withLock { $0.workspaceIDs = ["org_two", "org_three"] }
    await service.refreshWorkspaces()
    XCTAssertNil(service.presentationScopeID)
    XCTAssertNil(service.activeWorkspaceID)
    XCTAssertTrue(service.needsWorkspaceSelection)
  }

  func testPendingInvitationPreventsCreatingAnUnwantedPersonalWorkspace() async throws {
    let (provider, service) = try await firstLogin { $0.hasInvitation = true }
    XCTAssertNil(service.scopeID)
    let invitation = try XCTUnwrap(service.currentMemberships?.setup.invitations.first)
    try await service.acceptInvitation(invitation)
    XCTAssertEqual(service.activeWorkspaceID, invitation.publicOrganizationData.id)
    XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 0)
  }

  func testCreationDisabledLeavesANewMemberWithoutAWorkspaceToken() async throws {
    let (provider, service) = try await firstLogin { $0.canCreateWorkspace = false }
    XCTAssertTrue(service.needsWorkspaceSelection)
    XCTAssertNil(service.scopeID)
    XCTAssertTrue(service.workspaces.isEmpty)
    XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 0)
  }

  func testActivationRecoveryReusesTheWorkspaceThatWasAlreadyCreated() async throws {
    let (provider, service) = try await firstLogin { $0.failActivation = true }
    XCTAssertNotNil(service.errorMessage)
    XCTAssertNil(service.scopeID)
    provider.state.withLock { $0.failActivation = false }
    await service.refreshWorkspaces()
    XCTAssertEqual(service.activeWorkspaceID, "org_created")
    XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 1)
  }

  func testFirstLoginCannotCreateUntilTheMembershipLookupSucceeds() async throws {
    let (provider, service) = try await firstLogin { $0.failMemberships = true }
    XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 0)
    XCTAssertNil(service.scopeID)
    provider.state.withLock {
      $0.workspaceIDs = ["org_existing"]
      $0.failMemberships = false
    }
    await service.refreshWorkspaces()
    XCTAssertEqual(service.activeWorkspaceID, "org_existing")
    XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 0)
  }

  func testWorkspaceAtTheEndOfALongListCanReceiveANotification() async throws {
    let ids = (1...103).map { "org_\($0)" }
    let (_, service) = try await restored {
      $0.workspaceIDs = ids
      $0.activeWorkspaceID = ids.first
    }
    try await service.switchWorkspace("org_103")
    XCTAssertEqual(service.workspaces.map(\.id), ids)
    XCTAssertEqual(service.activeWorkspaceID, "org_103")
  }
}

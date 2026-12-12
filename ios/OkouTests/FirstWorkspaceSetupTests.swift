import XCTest

@testable import Okou

@MainActor
final class FirstWorkspaceSetupTests: XCTestCase {
  func testFirstWorkspaceRequiresMembershipOrExplicitCreationAuthority() async throws {
    enum Setup: CaseIterable { case invited, creationDisabled, activationFailed }
    for setup in Setup.allCases {
      let (provider, service) = try await session {
        $0.activeWorkspaceID = nil
        $0.workspaceIDs = []
        $0.pending = true
        $0.canCreateWorkspace = setup != .creationDisabled
        $0.hasInvitation = setup == .invited
        $0.failActivation = setup == .activationFailed
      }
      defer { await provider.closeIdentity() }
      await service.refresh()
      XCTAssertNil(service.scopeID)
      switch setup {
      case .creationDisabled:
        XCTAssertTrue(service.needsWorkspaceSelection)
        XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 0)
        continue
      case .invited:
        let invitation = try XCTUnwrap(service.membershipResources?.setup.invitations.first)
        try await service.acceptInvitation(invitation)
        XCTAssertEqual(service.activeWorkspaceID, invitation.publicOrganizationData.id)
        XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 0)
      case .activationFailed:
        XCTAssertNotNil(service.errorMessage)
        provider.state.withLock { $0.failActivation = false }
        await service.refresh()
        XCTAssertEqual(service.activeWorkspaceID, "org_created")
        XCTAssertEqual(provider.state.withLock { $0.createdWorkspaces }, 1)
      }
      try await assertToken(service)
    }
  }
}

import XCTest

@testable import Okou

@MainActor
final class ExtensionAuthenticationTests: XCTestCase {
  func testExtensionCannotUseTheOriginalScopeAfterWorkspaceSwitch() async throws {
    try await assertRetiredScope(signOut: false)
  }

  func testExtensionCannotUseTheOriginalScopeAfterSignOut() async throws {
    try await assertRetiredScope(signOut: true)
  }

  private func assertRetiredScope(signOut: Bool) async throws {
    let provider = try AuthenticationHTTPFixture()
    addTeardownBlock { await provider.close() }
    let application = try await provider.authentication()
    let extensionSession = ExtensionAuthentication(clerk: try XCTUnwrap(application.clerk))
    let scope = try await extensionSession.authenticate()
    _ = try await extensionSession.token(for: scope)
    provider.state.withLock {
      if signOut { $0.signedOut = true } else { $0.activeWorkspaceID = "org_two" }
    }
    do {
      _ = try await extensionSession.token(for: scope)
      XCTFail("A retired scope must not receive a token")
    } catch ExtensionAuthentication.SessionError.unavailable {
    }
  }
}

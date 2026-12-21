import ClerkKit
import Foundation

/// The extension captures one authenticated scope and never follows an account switch.
@MainActor
final class ExtensionAuthentication {
  struct Scope: Sendable {
    let sessionID: String
    let userID: String
    let workspaceID: String
  }

  let clerk: Clerk

  init(clerk: Clerk) { self.clerk = clerk }

  static func live(bundle: Bundle = .main) throws -> ExtensionAuthentication {
    guard let key = bundle.object(forInfoDictionaryKey: "ClerkPublishableKey") as? String,
      key.hasPrefix("pk_live_") || key.hasPrefix("pk_test_")
    else { throw SessionError.unavailable }
    return ExtensionAuthentication(
      clerk: Clerk.configure(
        publishableKey: key,
        options: .init(
          telemetryEnabled: false, keychainConfig: PushConfiguration.keychain(bundle: bundle))))
  }

  func authenticate() async throws -> Scope {
    if clerk.environment == nil { try await clerk.refreshEnvironment() }
    try await clerk.refreshClient()
    try Task.checkCancellation()
    guard let identity = clerk.session, clerk.isAuthFlowComplete, let userID = clerk.user?.id,
      let workspaceID = identity.lastActiveOrganizationId
    else { throw SessionError.unavailable }
    return Scope(sessionID: identity.id, userID: userID, workspaceID: workspaceID)
  }

  func token(for scope: Scope) async throws -> String {
    try await clerk.refreshClient()
    guard matches(scope), let identity = clerk.session,
      let token = try await identity.getToken(), matches(scope)
    else { throw SessionError.unavailable }
    // This fences the requested scope; only the API verifies the JWT and grants access.
    let parts = token.split(separator: ".", omittingEmptySubsequences: false)
    guard parts.count == 3 else { throw SessionError.unavailable }
    var encoded = String(parts[1]).replacingOccurrences(of: "-", with: "+").replacingOccurrences(
      of: "_", with: "/")
    encoded += String(repeating: "=", count: (4 - encoded.count % 4) % 4)
    guard let data = Data(base64Encoded: encoded),
      let claims = try? JSONDecoder().decode(Claims.self, from: data),
      claims.sub == scope.userID, claims.sid == scope.sessionID,
      (claims.o?.id ?? claims.organizationID) == scope.workspaceID
    else { throw SessionError.unavailable }
    try Task.checkCancellation()
    return token
  }

  private func matches(_ scope: Scope) -> Bool {
    clerk.isAuthFlowComplete && clerk.session?.id == scope.sessionID
      && clerk.user?.id == scope.userID
      && clerk.session?.lastActiveOrganizationId == scope.workspaceID
  }

  private struct Claims: Decodable {
    struct Organization: Decodable { let id: String }
    let sub: String
    let sid: String
    let organizationID: String?
    let o: Organization?
    enum CodingKeys: String, CodingKey {
      case sub, sid, o
      case organizationID = "org_id"
    }
  }

  enum SessionError: LocalizedError {
    case unavailable
    var errorDescription: String? {
      String(localized: "Open Okou and sign in before sharing.", table: "ShareChat")
    }
  }
}

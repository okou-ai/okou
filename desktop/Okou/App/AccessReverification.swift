import ClerkKit
import ClerkKitUI
import OkouCore

extension ClerkSessionSource {
  static func reverifyAccess(for identity: DesktopSessionIdentity?) async throws {
    guard let identity else { throw CancellationError() }
    func checkSession() throws {
      try Task.checkCancellation()
      guard let active = Clerk.shared.session, active.status == .active,
        active.id == identity.sessionId, active.lastActiveOrganizationId == identity.organizationId
      else { throw CancellationError() }
    }
    try checkSession()
    do {
      // The API already checked freshness. Only present the challenge here so
      // Clerk never owns or replays the access mutation.
      try await Clerk.shared.reverify(.strict)
    } catch is ReverificationCancelledError {
      throw CancellationError()
    }
    try checkSession()
  }
}

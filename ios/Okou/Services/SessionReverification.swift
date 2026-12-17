import ClerkKit
import ClerkKitUI

extension SessionReverification {
  /// The API already checked freshness, so this only presents Clerk's sheet. It offers every
  /// factor the account has, passkeys included, at the `strict` level the API requires.
  func challenge(_ clerk: Clerk) async throws {
    do {
      try await clerk.reverify(.strict)
    } catch is ReverificationCancelledError {
      throw CancellationError()
    }
  }
}

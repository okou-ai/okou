import Foundation
import OSLog
import UIKit

/// Report a read once. The next invalidation or explicit refresh owns the next request.
@MainActor
enum ChatRead {
  static func perform<Value: Sendable>(
    _ operation: String,
    body: @MainActor () async throws -> Value
  ) async throws -> Value {
    try Task.checkCancellation()
    let startedIn = UIApplication.shared.applicationState.rawValue
    do {
      let result = try await body()
      try Task.checkCancellation()
      return result
    } catch {
      if Task.isCancelled || error is CancellationError
        || (error as? URLError)?.code == .cancelled
      {
        throw CancellationError()
      }
      let failure = error as NSError
      let endedIn = UIApplication.shared.applicationState.rawValue
      Logger(subsystem: "ai.okou.ios", category: "ChatSync")
        .notice(
          "event=chat.read.failed operation=\(operation, privacy: .public) error_domain=\(failure.domain, privacy: .public) error_code=\(failure.code) app_state_started=\(startedIn) app_state_ended=\(endedIn)"
        )
      throw error
    }
  }
}

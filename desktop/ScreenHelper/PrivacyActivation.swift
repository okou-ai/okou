import Foundation

/// WindowServer and ScreenCaptureKit publish new panels independently.
/// A missing owner is transient. A failed stream must be drained before retrying.
@MainActor
struct PrivacyActivation {
  var timeout: Duration = .seconds(1)

  func start<Owner>(
    covered: () -> Bool,
    startFilteredStream: @MainActor () async throws -> Owner?
  ) async throws -> Owner? {
    let deadline = ContinuousClock.now + timeout
    while true {
      try Task.checkCancellation()
      if covered() {
        do {
          if let owner = try await startFilteredStream() {
            // Displays can change while ScreenCaptureKit starts.
            return covered() ? owner : nil
          }
        } catch is CancellationError {
          throw CancellationError()
        } catch {
          return nil
        }
      }
      guard ContinuousClock.now < deadline else { return nil }
      try await Task.sleep(for: .milliseconds(16))
    }
  }
}

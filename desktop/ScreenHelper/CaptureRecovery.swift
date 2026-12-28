import Foundation
import ScreenCaptureKit

/// WindowServer can interrupt a stream during unlock without changing the display.
/// Limit restarts across replacement streams, including failures during startup.
struct CaptureRecovery {
  private var attempts: [ContinuousClock.Instant] = []

  mutating func delay(after error: Error, at now: ContinuousClock.Instant = .now) throws -> Duration
  {
    guard let failure = error as? SCStreamError, Self.transient(failure.code) else {
      throw error
    }
    attempts.removeAll { now - $0 >= .seconds(5) }
    guard attempts.count < 3 else { throw error }
    attempts.append(now)
    return .milliseconds(100 * attempts.count)
  }

  private static func transient(_ code: SCStreamError.Code) -> Bool {
    if #available(macOS 15, *), code == .systemStoppedStream { return true }
    switch code {
    case .failedApplicationConnectionInterrupted, .failedApplicationConnectionInvalid,
      .failedToStart, .internalError, .noCaptureSource, .noDisplayList:
      return true
    default:
      // Includes userStopped, userDeclined and unknown future errors.
      return false
    }
  }
}

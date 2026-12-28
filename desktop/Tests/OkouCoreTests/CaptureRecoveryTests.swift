import ScreenCaptureKit
import XCTest

@testable import ScreenClipboard

final class CaptureRecoveryTests: XCTestCase {
  func testInterruptedStreamAndReplacementStartsShareABoundedWindow() throws {
    var recovery = CaptureRecovery()
    let now = ContinuousClock.now
    let interrupted = SCStreamError(.failedApplicationConnectionInterrupted)
    let starting = SCStreamError(.failedToStart)
    XCTAssertEqual(try recovery.delay(after: interrupted, at: now), .milliseconds(100))
    XCTAssertEqual(try recovery.delay(after: starting, at: now + .seconds(1)), .milliseconds(200))
    XCTAssertEqual(try recovery.delay(after: starting, at: now + .seconds(2)), .milliseconds(300))
    XCTAssertThrowsError(try recovery.delay(after: interrupted, at: now + .seconds(4)))
    let later = try recovery.delay(after: interrupted, at: now + .seconds(8))
    XCTAssertEqual(later, .milliseconds(100))
  }

  func testOnlySystemInterruptionsCanRestartScreenSharing() {
    var recovery = CaptureRecovery()
    if #available(macOS 15, *) {
      XCTAssertNoThrow(try recovery.delay(after: SCStreamError(.systemStoppedStream)))
    }
    XCTAssertThrowsError(try recovery.delay(after: SCStreamError(.userStopped)))
    XCTAssertThrowsError(try recovery.delay(after: SCStreamError(.userDeclined)))
    XCTAssertThrowsError(try recovery.delay(after: CancellationError()))
  }
}

import UIKit
import XCTest

@testable import Okou

@MainActor
final class ComputerOrientationTests: XCTestCase {
  func testBackgroundDenialRestoresPortraitAndLetsTheViewerRetry() async throws {
    let host = UIViewController()
    let window = try await mountNativeHost(host)
    defer { unmount(window) }
    var deny: ComputerOrientation.Failure?
    let orientation = ComputerOrientation { _, _, failure in deny = failure }

    var showsAlert = false
    orientation.rotate(host.view, landscape: true) {
      MainActor.preconditionIsolated()
      showsAlert = true
    }
    XCTAssertEqual(orientation.supportedOrientations(for: window), .landscape)
    await rejectOffMain(try XCTUnwrap(deny))
    XCTAssertTrue(showsAlert)
    XCTAssertEqual(orientation.supportedOrientations(for: window), .portrait)

    orientation.rotate(host.view, landscape: true) { XCTFail("Retry failed") }
    XCTAssertEqual(orientation.supportedOrientations(for: window), .landscape)
  }

  func testLateDenialCannotUndoANewerRotationOfTheSameViewer() async throws {
    let host = UIViewController()
    let window = try await mountNativeHost(host)
    defer { unmount(window) }
    var deny: ComputerOrientation.Failure?
    let orientation = ComputerOrientation { _, _, failure in deny = failure }

    orientation.rotate(host.view, landscape: true) { XCTFail("Stale landscape alert") }
    let first = try XCTUnwrap(deny)
    orientation.rotate(host.view, landscape: false) { XCTFail("Stale portrait alert") }
    let second = try XCTUnwrap(deny)
    orientation.rotate(host.view, landscape: true) { XCTFail("Current request failed") }
    await rejectOffMain(second)
    await rejectOffMain(first)
    XCTAssertEqual(orientation.supportedOrientations(for: window), .landscape)
  }

  func testClosingDuringPortraitTransitionRetiresTheAlertBeforeUnmount() async throws {
    let host = UIViewController()
    let window = try await mountNativeHost(host)
    defer { unmount(window) }
    var deny: ComputerOrientation.Failure?
    let orientation = ComputerOrientation { _, _, failure in deny = failure }

    orientation.rotate(host.view, landscape: true) { XCTFail("Landscape failed") }
    orientation.rotate(host.view, landscape: false) { XCTFail("Alert after close") }
    let portrait = try XCTUnwrap(deny)
    orientation.release(host.view)
    await rejectOffMain(portrait)
    XCTAssertEqual(orientation.supportedOrientations(for: window), .portrait)
  }

  private func rejectOffMain(_ deny: @escaping ComputerOrientation.Failure) async {
    await withCheckedContinuation { continuation in
      DispatchQueue.global().async {
        dispatchPrecondition(condition: .notOnQueue(.main))
        deny(CocoaError(.userCancelled))
        // Queue this after the callback's recovery so negative assertions see its result.
        DispatchQueue.main.async { continuation.resume() }
      }
    }
  }
}

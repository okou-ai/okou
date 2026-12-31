import Foundation
import OkouCore
import XCTest

@MainActor
final class StartupTelemetryTests: XCTestCase {
  private func stallMainThread() {
    // Block past the former five-second threshold. An async wait would let the main queue run.
    Thread.sleep(forTimeInterval: 7)
  }

  func testMainThreadStallReportsOnlySanitizedStartupFailures() async throws {
    let collector = try SentryHTTPCollector(tags: ["readOnlyVolume": "true"])
    addTeardownBlock { try await collector.close() }
    let privatePath = "/Users/private-user/Library/Application Support/Okou/preferences.json"
    DesktopTelemetry.captureStartupFailure(
      DesktopFailure("invalid_preferences", "Unable to read \(privatePath)"), phase: .profile)
    let beforeStall = try await collector.events(expectedCount: 1)
    XCTAssertEqual(beforeStall.first?["tags"]["startupPhase"].string, "profile")

    stallMainThread()

    DesktopTelemetry.captureStartupFailure(
      CocoaError(.fileReadNoPermission, userInfo: [NSFilePathErrorKey: privatePath]),
      phase: .configuration)

    let events = try await collector.events(expectedCount: 2)
    XCTAssertEqual(events.count, 2)
    let profile = try XCTUnwrap(events.first { $0["tags"]["startupPhase"].string == "profile" })
    XCTAssertEqual(profile["level"].string, "error")
    XCTAssertEqual(
      profile["message"]["formatted"].string,
      "Desktop startup failed (profile: invalid_preferences)")
    XCTAssertEqual(profile["fingerprint"].array?.compactMap(\.string), ["desktop-startup"])
    XCTAssertEqual(profile["tags"]["startupFailureCode"].string, "invalid_preferences")
    XCTAssertEqual(profile["tags"]["readOnlyVolume"].string, "true")
    let configuration = try XCTUnwrap(
      events.first { $0["tags"]["startupPhase"].string == "configuration" })
    XCTAssertEqual(configuration["fingerprint"].array?.compactMap(\.string), ["desktop-startup"])
    XCTAssertEqual(configuration["tags"]["startupFailureCode"].string, "NSCocoaErrorDomain#257")
    for event in events {
      XCTAssertFalse(event.formatted.contains("private-user"))
    }
  }

  func testAnotherRunningCopyIsReportedSeparatelyAtInfoLevel() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    DesktopTelemetry.captureStartupFoundRunningCopy(
      otherCopyVersion: "0.60.0", otherCopyReadOnlyVolume: true)
    // Only a version number is reported, never other text read from the other bundle.
    DesktopTelemetry.captureStartupFoundRunningCopy(
      otherCopyVersion: "/Users/private-user/Okou.app", otherCopyReadOnlyVolume: false)

    let events = try await collector.events(expectedCount: 2)
    XCTAssertEqual(events.count, 2)
    for event in events {
      XCTAssertEqual(event["level"].string, "info")
      XCTAssertEqual(
        event["fingerprint"].array?.compactMap(\.string), ["desktop-startup-running-copy"])
      XCTAssertEqual(event["tags"]["startupPhase"].string, "instance_lock")
      XCTAssertEqual(event["tags"]["startupFailureCode"].string, "already_running")
      XCTAssertFalse(event.formatted.contains("private-user"))
    }
    let readOnly = try XCTUnwrap(
      events.first { $0["tags"]["otherCopyReadOnlyVolume"].string == "true" })
    XCTAssertEqual(readOnly["tags"]["otherCopyVersion"].string, "0.60.0")
    let writable = try XCTUnwrap(
      events.first { $0["tags"]["otherCopyReadOnlyVolume"].string == "false" })
    XCTAssertNil(writable["tags"]["otherCopyVersion"].string)
  }
}

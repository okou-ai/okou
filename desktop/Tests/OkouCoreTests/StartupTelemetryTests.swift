import Foundation
import Sentry
import XCTest

@testable import OkouCore

@MainActor
final class StartupTelemetryTests: XCTestCase {
  func testHangIncludesEarlierMainThreadSamplesAndLifecycleContext() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let diagnostics = try XCTUnwrap(DesktopTelemetry.hangs)
    diagnostics.setActive(true)
    diagnostics.didWake()
    diagnostics.setUpdatePhase(.installing)
    try collector.blockMainQueueUntilEvent()

    let events = try await collector.events(expectedCount: 1)
    let event = try XCTUnwrap(events.first)
    let exception = try XCTUnwrap(event["exception"]["values"].array?.first)
    XCTAssertEqual(exception["mechanism"]["type"].string, "AppHang")
    XCTAssertEqual(exception["value"].string, "App hanging for at least 5000 ms.")
    let hang = event["contexts"]["desktopHang"]
    XCTAssertEqual(hang["appActive"].bool, true)
    XCTAssertEqual(hang["updatePhase"].string, "installing")
    XCTAssertNotNil(hang["secondsSinceWake"].number)
    let samples = try XCTUnwrap(hang["mainThreadSamples"].array)
    XCTAssertTrue((2...3).contains(samples.count))
    var previous = 0.0
    for sample in samples {
      let delay = try XCTUnwrap(sample["delayMs"].number)
      XCTAssertGreaterThan(delay, previous)
      previous = delay
      let frames = try XCTUnwrap(sample["frames"].array)
      XCTAssertTrue((1...32).contains(frames.count))
      for frame in frames {
        let text = try XCTUnwrap(frame.string)
        XCTAssertTrue(text.contains("+0x"))
        XCTAssertFalse(text.contains("/"))
      }
    }
  }

  func testBackgroundHangPreservesExistingContextWithoutInventingAWake() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let diagnostics = try XCTUnwrap(DesktopTelemetry.hangs)
    diagnostics.setActive(true)
    diagnostics.setActive(false)
    diagnostics.setUpdatePhase(.downloading)
    diagnostics.setUpdatePhase(.idle)
    let hang = Event(level: .error)
    let exception = Exception(value: "Test hang", type: "App Hanging")
    exception.mechanism = Mechanism(type: "AppHang")
    hang.exceptions = [exception]
    hang.context = ["existing": ["key": "value"]]
    SentrySDK.capture(event: hang)
    let events = try await collector.events(expectedCount: 1)
    let contexts = try XCTUnwrap(events.first)["contexts"]
    XCTAssertEqual(contexts["existing"]["key"].string, "value")
    XCTAssertEqual(contexts["desktopHang"]["appActive"].bool, false)
    XCTAssertEqual(contexts["desktopHang"]["updatePhase"].string, "idle")
    XCTAssertEqual(contexts["desktopHang"]["secondsSinceWake"], .null)
    XCTAssertEqual(contexts["desktopHang"]["mainThreadSamples"], .array([]))
  }

  func testStartupFailureReportsItsPhaseAndCodeWithoutTheErrorDescription() async throws {
    let collector = try SentryHTTPCollector(tags: ["readOnlyVolume": "true"])
    addTeardownBlock { try await collector.close() }
    let privatePath = "/Users/private-user/Library/Application Support/Okou/preferences.json"
    DesktopTelemetry.captureStartupFailure(
      DesktopFailure("invalid_preferences", "Unable to read \(privatePath)"), phase: .profile)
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
      XCTAssertEqual(event["contexts"]["desktopHang"], .null)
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
      XCTAssertEqual(event["contexts"]["desktopHang"], .null)
    }
    let readOnly = try XCTUnwrap(
      events.first { $0["tags"]["otherCopyReadOnlyVolume"].string == "true" })
    XCTAssertEqual(readOnly["tags"]["otherCopyVersion"].string, "0.60.0")
    let writable = try XCTUnwrap(
      events.first { $0["tags"]["otherCopyReadOnlyVolume"].string == "false" })
    XCTAssertNil(writable["tags"]["otherCopyVersion"].string)
  }
}

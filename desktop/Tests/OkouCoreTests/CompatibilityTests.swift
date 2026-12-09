import Foundation
import XCTest

@testable import OkouCore

/// A claimed command as the API would deliver it, with only the fields a test varies.
private func claimedCommand(
  kind: String = "directories.list", payload: ComputerUseCommandClaim.Command.Payload = .init(),
  timeoutMs: Int? = 60_000,
  createdAt: String, claimedAt: String?
) -> ComputerUseCommandClaim.Command {
  ComputerUseCommandClaim.Command(
    id: "command", kind: .init(rawValue: kind), status: .running, hostId: nil, hostName: nil,
    payload: payload, timeoutMs: timeoutMs, createdAt: createdAt,
    claimedAt: claimedAt, completedAt: nil)
}

final class CompatibilityTests: XCTestCase {
  func testAPIUsesTheCanonicalServiceOriginForProductionAndPreview() {
    for (source, expected) in [
      ("https://app.okou.ai", "https://api.okou.ai"),
      ("https://pr-42-app.omby.ai", "https://pr-42-api.vm6.ai"),
      ("https://staging-app.omby.ai", "https://staging-api.vm6.ai"),
      ("https://pr-42-app-okou-app-preview.vm0.workers.dev", "https://pr-42-api.vm6.ai"),
      ("http://localhost:3002", "http://localhost:3002"),
    ] { XCTAssertEqual(ServiceOrigin.api(for: URL(string: source)!).absoluteString, expected) }
  }
  func testExistingElectronPreferencesSurviveNativeWrites() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    let id = UUID().uuidString.lowercased()
    let original: JSONValue = .object([
      "computerUseInstallationId": .string(id), "keepAwakeEnabled": .bool(true),
      "desktopLoginMethod": .string("browser"), "unrelatedPreference": .string("preserve"),
    ])
    let url = directory.appendingPathComponent("desktop-preferences.json")
    try JSONEncoder().encode(original).write(to: url)
    let preferences = try Preferences(directory: directory)
    XCTAssertEqual(try preferences.installationId, id)
    XCTAssertTrue(preferences.bool("keepAwakeEnabled"))
    try preferences.set("keepAwakeEnabled", .bool(false))
    let reopened = try Preferences(directory: directory)
    XCTAssertEqual(try reopened.installationId, id)
    let stored = try JSONDecoder().decode(JSONValue.self, from: Data(contentsOf: url))
    XCTAssertEqual(stored["unrelatedPreference"].string, "preserve")
  }
  func testCorruptPreferencesAreReportedWithoutReplacingInstallationIdentity() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    let url = directory.appendingPathComponent("desktop-preferences.json")
    try Data("[1]".utf8).write(to: url)
    XCTAssertThrowsError(try Preferences(directory: directory))
    XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "[1]")
  }
  func testExpiredClaimNeverReceivesAnExecutionBudget() throws {
    let claim = claimedCommand(
      timeoutMs: 1000, createdAt: "2026-10-07T00:00:00.000Z",
      claimedAt: "2026-10-07T00:00:02.000Z")
    XCTAssertEqual(try CommandBudget(command: claim, claimStarted: .now).remaining, 0)
    let invalid = claimedCommand(
      timeoutMs: 1000, createdAt: "2026-10-07T00:00:00.000Z", claimedAt: nil)
    XCTAssertThrowsError(try CommandBudget(command: invalid, claimStarted: .now))
  }
}

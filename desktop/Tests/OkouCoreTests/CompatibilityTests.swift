import Foundation
import XCTest

@testable import OkouCore

final class CompatibilityTests: XCTestCase {
  func testLegacyClientRetainsItsDirectWorkerOrigin() throws {
    for (source, expected) in [
      ("https://app.okou.ai", "https://api.okou.ai"),
      ("https://pr-42-app.omby.ai", "https://okou-api-preview-pr-42.vm0.workers.dev"),
      ("https://staging-app.omby.ai", "https://okou-api-preview-staging.vm0.workers.dev"),
      (
        "https://pr-42-app-okou-app-preview.vm0.workers.dev",
        "https://okou-api-preview-pr-42.vm0.workers.dev"
      ),
      ("http://localhost:3002", "http://localhost:3002"),
    ] {
      let url = try XCTUnwrap(URL(string: source))
      XCTAssertEqual(ServiceOrigin.api(for: url, usePreviewGateway: false).absoluteString, expected)
    }
  }
  func testPreviewGatewayPreservesTheAppReferenceAndProductionOrigin() throws {
    for (source, expected) in [
      ("https://pr-42-app.omby.ai", "https://pr-42-api.omby.ai"),
      ("https://staging-app.omby.ai", "https://staging-api.omby.ai"),
      ("https://pr-42-app-okou-app-preview.vm0.workers.dev", "https://pr-42-api.omby.ai"),
      ("https://app.okou.ai", "https://api.okou.ai"),
      ("http://localhost:3002", "http://localhost:3002"),
    ] {
      let url = try XCTUnwrap(URL(string: source))
      XCTAssertEqual(ServiceOrigin.api(for: url).absoluteString, expected)
      XCTAssertEqual(ServiceOrigin.api(for: url, usePreviewGateway: true).absoluteString, expected)
    }
  }
  func testPreviewCredentialIsIsolatedToTheConfiguredAPIRoutes() throws {
    let api = try XCTUnwrap(URL(string: "https://okou-api-preview-pr-42.vm0.workers.dev"))
    func header(_ url: URL, origin: URL, credential: String? = "test") -> String? {
      var request = URLRequest(url: url)
      ServiceOrigin.authorizePreview(&request, apiURL: origin, credential: credential)
      return request.value(forHTTPHeaderField: "x-vercel-protection-bypass")
    }
    let directory = api.appendingPathComponent("api/remote-devices/directory")
    XCTAssertEqual(header(directory, origin: api), "test")
    XCTAssertNil(header(directory, origin: api, credential: nil))
    XCTAssertNil(header(api.appendingPathComponent("elsewhere"), origin: api))
    let canary = try XCTUnwrap(URL(string: "https://pr-59648-api.omby.ai"))
    let staged = try XCTUnwrap(URL(string: "https://staging-api.omby.ai"))
    let canaryAuth = canary.appendingPathComponent("api/auth/me")
    XCTAssertEqual(header(canaryAuth, origin: canary), "test")
    XCTAssertEqual(header(staged.appendingPathComponent("api/auth/me"), origin: staged), "test")
    XCTAssertNil(header(canaryAuth, origin: staged))
    XCTAssertNil(header(canaryAuth, origin: api))
    let other = try XCTUnwrap(URL(string: "https://okou-api-preview-pr-43.vm0.workers.dev/api/auth/me"))
    XCTAssertNil(header(other, origin: api))
    for value in [
      "https://api.okou.ai", "http://okou-api-preview-pr-42.vm0.workers.dev",
      "https://pr-0-api.omby.ai", "https://pr-01-api.omby.ai", "https://pr-42-api.omby.ai:8443",
      "https://pr-42-api.omby.ai.example.org", "https://user@pr-42-api.omby.ai",
      "https://okou-api-preview-pr-42.vm0.workers.dev.example.org",
    ] {
      let origin = try XCTUnwrap(URL(string: value))
      XCTAssertNil(header(origin.appendingPathComponent("api/auth/me"), origin: origin))
    }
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
}

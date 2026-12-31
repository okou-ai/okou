import Foundation
import XCTest

@testable import OkouCore

final class DesktopProfileTests: XCTestCase {
  private let directory = FileManager.default.temporaryDirectory.appendingPathComponent(
    UUID().uuidString)

  private func profile(_ id: String?) throws -> DesktopProfile {
    try DesktopProfile(directory: directory, bundleIdentifier: "ai.okou.desktop.dev", previewID: id)
  }

  func testPreviewUsesSeparateSignInAndInstallationAcrossLaunches() throws {
    defer { try? FileManager.default.removeItem(at: directory) }
    let original = try profile(nil)
    XCTAssertEqual(original.directory, directory)
    XCTAssertEqual(original.keychainService, "ai.okou.desktop.dev.native-auth")
    let existing = try Preferences(directory: directory).installationId
    let id = UUID().uuidString
    let first = try profile(id)
    let reopened = try profile(id.lowercased())
    let another = try profile(UUID().uuidString)
    XCTAssertNotEqual(first.keychainService, original.keychainService)
    XCTAssertNotEqual(first.keychainService, another.keychainService)
    XCTAssertEqual(first.keychainService, reopened.keychainService)
    let installation = try Preferences(directory: first.directory).installationId
    XCTAssertNotEqual(installation, existing)
    XCTAssertEqual(try Preferences(directory: reopened.directory).installationId, installation)
    XCTAssertNotEqual(try Preferences(directory: another.directory).installationId, installation)
    XCTAssertEqual(try Preferences(directory: directory).installationId, existing)
  }

  func testReleaseKeepsItsExistingProfile() throws {
    let identifier = "TEAM.ai.okou.desktop"
    let release = try DesktopProfile(
      directory: directory, bundleIdentifier: "ai.okou.desktop", previewID: UUID().uuidString,
      applicationIdentifier: identifier)
    XCTAssertEqual(release.directory, directory)
    XCTAssertEqual(release.keychainService, "ai.okou.desktop.native-auth")
    XCTAssertEqual(release.keychainAccessGroup, identifier)
  }

  func testOnlyTheSignedReleaseUsesItsOwnKeychainGroup() throws {
    let unsigned = try DesktopProfile(
      directory: directory, bundleIdentifier: "ai.okou.desktop", previewID: nil)
    let otherApp = try DesktopProfile(
      directory: directory, bundleIdentifier: "ai.okou.desktop", previewID: nil,
      applicationIdentifier: "TEAM.ai.okou.other")
    let preview = try DesktopProfile(
      directory: directory, bundleIdentifier: "ai.okou.desktop.dev", previewID: UUID().uuidString,
      applicationIdentifier: "TEAM.ai.okou.desktop.dev")
    XCTAssertNil(unsigned.keychainAccessGroup)
    XCTAssertNil(otherApp.keychainAccessGroup)
    XCTAssertNil(preview.keychainAccessGroup)
  }

  func testInvalidPreviewProfileCannotFallBackToSharedCredentials() {
    for input in ["", "not-a-uuid", "../\(UUID().uuidString)"] {
      XCTAssertThrowsError(try profile(input)) { error in
        XCTAssertEqual((error as? DesktopFailure)?.code, "invalid_configuration")
      }
    }
  }
}

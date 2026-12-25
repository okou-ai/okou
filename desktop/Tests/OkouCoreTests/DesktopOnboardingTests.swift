import Foundation
import XCTest

@testable import OkouCore

@MainActor
final class DesktopOnboardingTests: XCTestCase {
  private let directory = FileManager.default.temporaryDirectory
    .appendingPathComponent(UUID().uuidString, isDirectory: true)
  private let platform = URL(string: "https://app.example.test")!
  private let host = UUID().uuidString.lowercased()
  private var opened: [URL] = []
  private var browserAvailable = true
  private var online = true

  private func setup(_ api: APIClient, org: String = "org", google: Bool = false) throws
    -> DesktopOnboarding?
  {
    DesktopOnboarding(
      preferences: try Preferences(directory: directory),
      owner: .init(userId: "user", sessionId: UUID().uuidString, organizationId: org),
      googleAvailable: google, api: api, platform: platform, token: { _ in "signed-in" },
      currentHost: { self.online ? self.host : nil },
      open: {
        self.opened.append($0)
        return self.browserAvailable
      })
  }

  private func waitFor(_ ready: () -> Bool) async throws {
    let deadline = ContinuousClock.now + .seconds(5)
    while !ready() {
      guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
      try await Task.sleep(for: .milliseconds(10))
    }
  }

  func testCodexOpensOfficialSignInAndWaitsForAnActiveAccount() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    let boundary = SyncURLProtocol.boundary
    boundary.set { request in
      XCTAssertEqual(request.request.value(forHTTPHeaderField: "Authorization"), "Bearer signed-in")
      switch request.request.url!.path {
      case "/api/me/3rd-party-subscriptions":
        let connected = boundary.capturedRequests.contains {
          $0.url?.path.hasSuffix("/complete") == true
        }
        request.reply(
          .object([
            "subscriptions": .array(
              connected
                ? [
                  .object([
                    "id": .string(UUID().uuidString), "type": .string("codex-oauth-token"),
                    "needsReconnect": .bool(false),
                  ])
                ] : [])
          ]))
      case "/api/model-providers/codex/device-auth/sessions":
        request.reply(
          .object([
            "browserUrl": .string("https://auth.openai.com/codex/device"),
            "verificationCode": .string("ABCD"), "sessionToken": .string("codex-test"),
            "interval": .number(1), "expiresIn": .number(60),
          ]))
      case "/api/model-providers/codex/device-auth/sessions/complete":
        request.reply(.object(["status": .string("complete")]))
      default: XCTFail("Unexpected request")
      }
    }
    let guide = try XCTUnwrap(setup(api))
    XCTAssertEqual(guide.providers, [.codex, .claude])
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    guide.connect(.codex)
    try await waitFor { guide.signIn != nil }
    XCTAssertEqual(opened.map(\.absoluteString), ["https://auth.openai.com/codex/device"])
    XCTAssertEqual(guide.signIn?.verificationCode, "ABCD")
    try await waitFor { !guide.busy }
    XCTAssertTrue(guide.connected(.codex))
    XCTAssertEqual(
      boundary.capturedBodies[1], .object(["scope": .string("personal"), "mode": .string("add")]))
    XCTAssertEqual(boundary.capturedBodies[2], .object(["sessionToken": .string("codex-test")]))
  }

  func testClaudeReconnectSubmitsCodeAndRequiresAccountConfirmation() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    let accountID = UUID().uuidString.lowercased()
    let boundary = SyncURLProtocol.boundary
    boundary.set { request in
      switch request.request.url!.path {
      case "/api/me/3rd-party-subscriptions":
        request.reply(
          .object([
            "subscriptions": .array([
              .object([
                "id": .string(accountID), "type": .string("claude-code-oauth-token"),
                "needsReconnect": .bool(true),
              ])
            ])
          ]))
      case "/api/model-providers/claude-code/device-auth/sessions":
        request.reply(
          .object([
            "browserUrl": .string("https://claude.com/cai/oauth/authorize"),
            "sessionToken": .string("claude-test"), "expiresIn": .number(60),
          ]))
      case "/api/model-providers/claude-code/device-auth/sessions/complete":
        request.reply(.object(["status": .string("complete")]))
      default: XCTFail("Unexpected request")
      }
    }
    let guide = try XCTUnwrap(setup(api))
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    guide.connect(.claude)
    try await waitFor { !guide.busy }
    XCTAssertEqual(opened.first?.host, "claude.com")
    XCTAssertEqual(
      boundary.capturedBodies.last,
      .object([
        "scope": .string("personal"), "mode": .string("reconnect"),
        "modelProviderId": .string(accountID),
      ]))
    guide.submit(" test-code\n")
    try await waitFor { !guide.busy }
    XCTAssertEqual(
      boundary.capturedBodies[2],
      .object([
        "sessionToken": .string("claude-test"), "authorizationCode": .string("test-code"),
      ]))
    XCTAssertFalse(guide.connected(.claude))
    XCTAssertNotNil(guide.error)
  }

  func testGoogleSignInCanBeCancelledBeforeContinuingWithoutAProject() async throws {
    let (api, session) = syncTestAPI()
    defer {
      session.invalidateAndCancel()
      try? FileManager.default.removeItem(at: directory)
    }
    let boundary = SyncURLProtocol.boundary
    boundary.set { request in
      switch request.request.url!.path {
      case "/api/me/3rd-party-subscriptions":
        request.reply(.object(["subscriptions": .array([])]))
      case "/api/model-providers/antigravity/device-auth/sessions":
        request.reply(
          .object([
            "browserUrl": .string("https://accounts.google.com/o/oauth2/v2/auth"),
            "sessionToken": .string("google-test"), "expiresIn": .number(60),
          ]))
      case "/api/model-providers/antigravity/device-auth/sessions/cancel":
        request.reply(.object(["status": .string("cancelled")]))
      default: XCTFail("Unexpected request")
      }
    }
    let guide = try XCTUnwrap(setup(api, google: true))
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    guide.connect(.google)
    try await waitFor { !guide.busy }
    XCTAssertEqual(opened.first?.host, "accounts.google.com")
    XCTAssertEqual(boundary.capturedBodies.last, .object(["mode": .string("add")]))
    guide.cancelSignIn()
    try await waitFor { !guide.busy }
    XCTAssertTrue(
      boundary.capturedBodies.contains(.object(["sessionToken": .string("google-test")])))
    guide.chooseProject()
    guide.selectFolder(nil)
    guide.openOkou()
    try await waitFor { !guide.busy }
    XCTAssertEqual(opened.last, platform)
    XCTAssertTrue(guide.finished)
  }

  func testRejectsUnexpectedSignInDestinationAndAllowsSkippingAfterFailure() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    SyncURLProtocol.boundary.set { request in
      switch request.request.url!.path {
      case "/api/me/3rd-party-subscriptions":
        request.reply(.object(["subscriptions": .array([])]))
      case "/api/model-providers/claude-code/device-auth/sessions":
        request.reply(
          .object([
            "browserUrl": .string("https://claude.com.example.test/sign-in"),
            "sessionToken": .string("private-token"), "expiresIn": .number(60),
          ]))
      default: XCTFail("Unexpected request")
      }
    }
    let guide = try XCTUnwrap(setup(api))
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    guide.connect(.claude)
    try await waitFor { !guide.busy }
    XCTAssertNotNil(guide.error)
    XCTAssertTrue(opened.isEmpty)
    guide.chooseProject()
    XCTAssertEqual(guide.step, .project)
  }

  func testPermissionRelaunchRestoresOnlySameWorkspaceAndReusesBoundFolderOnRetry() async throws {
    let (api, session) = syncTestAPI()
    defer {
      session.invalidateAndCancel()
      try? FileManager.default.removeItem(at: directory)
    }
    let folder = directory.appendingPathComponent("Tiny Project", isDirectory: true)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    let boundary = SyncURLProtocol.boundary
    let host = self.host
    boundary.set { request in
      XCTAssertEqual(request.request.url?.path, "/api/projects")
      if request.request.httpMethod == "GET" {
        let created = boundary.capturedBodies.first { $0["id"].string != nil }
        request.reply(
          .object([
            "projects": .array(
              [
                .object([
                  "id": .string(UUID().uuidString), "connectionId": .string(UUID().uuidString),
                  "path": .string(folder.path),
                ])
              ] + (created.map { [$0] } ?? []))
          ]))
      } else {
        let body = boundary.capturedBodies.last!
        XCTAssertEqual(body["name"].string, "Tiny Project")
        XCTAssertEqual(body["connectionId"].string, host)
        XCTAssertEqual(body["path"].string, folder.path)
        request.reply(body, status: 201)
      }
    }
    let guide = try XCTUnwrap(setup(api))
    guide.chooseProject()
    guide.selectFolder(folder)
    guide.stop()
    let other = try XCTUnwrap(setup(api, org: "other"))
    XCTAssertEqual(other.step, .subscription)
    XCTAssertNil(other.folder)
    let resumed = try XCTUnwrap(setup(api))
    XCTAssertEqual(resumed.step, .permissions)
    XCTAssertEqual(resumed.folder?.path, folder.path)
    online = false
    resumed.openOkou()
    XCTAssertFalse(resumed.busy)
    online = true
    browserAvailable = false
    resumed.openOkou()
    try await waitFor { !resumed.busy }
    XCTAssertNotNil(resumed.error)
    let id = try XCTUnwrap(boundary.capturedBodies.last?["id"].string)
    browserAvailable = true
    resumed.openOkou()
    try await waitFor { !resumed.busy }
    XCTAssertEqual(opened.last?.path, "/projects/\(id)")
    XCTAssertEqual(boundary.capturedRequests.map(\.httpMethod), ["GET", "POST", "GET"])
    XCTAssertTrue(resumed.finished)
    XCTAssertNil(try setup(api))
  }
}

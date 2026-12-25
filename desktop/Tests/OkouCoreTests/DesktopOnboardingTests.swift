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

  func testExistingAccountsAreCheckedBeforeConnectingAndRefreshedPerProvider() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    let boundary = SyncURLProtocol.boundary
    boundary.set { request in
      XCTAssertEqual(request.request.url?.path, "/api/me/3rd-party-subscriptions")
      let first = boundary.capturedRequests.count == 1
      request.reply(
        .object([
          "subscriptions": .array([
            .object([
              "id": .string(UUID().uuidString), "type": .string("codex-oauth-token"),
              "needsReconnect": .bool(true),
            ]),
            .object([
              "id": .string(UUID().uuidString), "type": .string("codex-oauth-token"),
              "isActive": .bool(first), "needsReconnect": .bool(false),
            ]),
            .object([
              "id": .string(UUID().uuidString), "type": .string("claude-code-oauth-token"),
              "needsReconnect": .bool(!first),
            ]),
          ])
        ]))
    }
    let guide = try XCTUnwrap(setup(api))
    XCTAssertEqual(guide.status(.codex), .checking)
    guide.connect(.codex)
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    XCTAssertEqual(guide.status(.codex), .connected)
    XCTAssertEqual(guide.status(.claude), .connected)
    guide.connect(.codex)
    guide.connect(.claude)
    XCTAssertFalse(guide.busy)
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    XCTAssertEqual(guide.status(.codex), .reconnect)
    XCTAssertEqual(guide.status(.claude), .reconnect)
    XCTAssertEqual(boundary.capturedRequests.map(\.httpMethod), ["GET", "GET"])
    XCTAssertTrue(opened.isEmpty)
  }

  func testProjectChoiceDoesNotWaitForSubscriptionsAndCanBeCleared() async throws {
    let (api, session) = syncTestAPI()
    defer {
      session.invalidateAndCancel()
      try? FileManager.default.removeItem(at: directory)
    }
    let guide = try XCTUnwrap(setup(api))
    SyncURLProtocol.boundary.set { $0.reply(.object(["subscriptions": .array([])])) }
    guide.refreshSubscriptions()
    guide.selectFolder(directory)
    XCTAssertEqual(guide.folder, directory)
    try await waitFor { !guide.busy }
    XCTAssertEqual(guide.status(.codex), .connect)
    guide.selectFolder(nil)
    let restarted = try XCTUnwrap(setup(api))
    XCTAssertNil(restarted.folder)
    restarted.openOkou()
    XCTAssertEqual(opened, [platform])
  }

  func testUnavailableFolderCanBeReplacedWithoutReauthorizing() async throws {
    let (api, session) = syncTestAPI()
    defer {
      session.invalidateAndCancel()
      try? FileManager.default.removeItem(at: directory)
    }
    let guide = try XCTUnwrap(setup(api))
    let existing = UUID().uuidString
    let host = self.host
    let directory = self.directory
    SyncURLProtocol.boundary.set { request in
      XCTAssertEqual(request.request.httpMethod, "GET")
      request.reply(
        .object([
          "projects": .array([
            .object([
              "id": .string(existing), "connectionId": .string(host),
              "path": .string(directory.path),
            ])
          ])
        ]))
    }
    guide.selectFolder(directory.appendingPathComponent("Missing"))
    await guide.importProject()
    XCTAssertNotNil(guide.projectError)
    guide.openOkou()
    XCTAssertTrue(opened.isEmpty)
    guide.selectFolder(directory)
    await guide.importProject()
    XCTAssertNil(guide.projectError)
    guide.openOkou()
    XCTAssertEqual(opened.first?.path, "/projects/\(existing)")
  }

  func testProjectWaitsForItsOwnChatWindowBeforeFinishingSetup() async throws {
    let (api, session) = syncTestAPI()
    defer {
      session.invalidateAndCancel()
      try? FileManager.default.removeItem(at: directory)
    }
    let id = UUID().uuidString
    let host = self.host
    let folder = directory
    SyncURLProtocol.boundary.set { request in
      XCTAssertEqual(request.request.httpMethod, "GET")
      request.reply(.object([
        "projects": .array([
          .object([
            "id": .string(id), "connectionId": .string(host), "path": .string(folder.path),
          ])
        ])
      ]))
    }
    let guide = try XCTUnwrap(setup(api))
    guide.selectFolder(folder)
    guide.openOkou { _, _ in XCTFail("The project is not imported yet") }
    await guide.importProject()
    var lateReady: (() -> Void)?
    guide.openOkou { url, ready in
      XCTAssertEqual(url, self.platform.appendingPathComponent("projects/\(id)"))
      lateReady = ready
    }
    XCTAssertFalse(guide.finished)
    guide.stop()
    try XCTUnwrap(lateReady)()
    XCTAssertFalse(guide.finished)

    let resumed = try XCTUnwrap(setup(api))
    XCTAssertEqual(resumed.folder?.path, folder.path)
    await resumed.importProject()
    resumed.openOkou { url, ready in
      XCTAssertEqual(url.path, "/projects/\(id)")
      XCTAssertFalse(resumed.finished)
      ready()
    }
    XCTAssertTrue(resumed.finished)
    XCTAssertTrue(opened.isEmpty)
    XCTAssertNil(try setup(api))
  }

  func testCodexShowsCodeBeforeExplicitApprovalAndWaitsForAnActiveAccount() async throws {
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
    XCTAssertEqual(guide.signInProvider, .codex)
    XCTAssertFalse(guide.openApprovalPage())
    try await waitFor { guide.signIn != nil }
    XCTAssertEqual(guide.signIn?.verificationCode, "ABCD")
    XCTAssertTrue(opened.isEmpty)
    guide.openApprovalPage()
    XCTAssertEqual(opened.map(\.absoluteString), ["https://auth.openai.com/codex/device"])
    try await waitFor { !guide.busy }
    XCTAssertEqual(guide.status(.codex), .connected)
    XCTAssertNil(guide.signInProvider)
    XCTAssertEqual(
      boundary.capturedBodies[1], .object(["scope": .string("personal"), "mode": .string("add")]))
    XCTAssertEqual(boundary.capturedBodies[2], .object(["sessionToken": .string("codex-test")]))
  }

  func testCodexCanBeClosedWhileWaitingWithoutOpeningAnApprovalPage() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    let boundary = SyncURLProtocol.boundary
    boundary.set { request in
      switch request.request.url!.path {
      case "/api/me/3rd-party-subscriptions":
        request.reply(.object(["subscriptions": .array([])]))
      case "/api/model-providers/codex/device-auth/sessions":
        request.reply(
          .object([
            "browserUrl": .string("https://auth.openai.com/codex/device"),
            "verificationCode": .string("ABCD"), "sessionToken": .string("codex-pending"),
            "interval": .number(1), "expiresIn": .number(60),
          ]))
      case "/api/model-providers/codex/device-auth/sessions/complete":
        request.reply(
          .object(["status": .string("pending"), "errorMessage": .string("Try again")]))
      case "/api/model-providers/codex/device-auth/sessions/cancel":
        XCTAssertEqual(boundary.capturedBodies.last?["sessionToken"].string, "codex-pending")
        request.reply(.object(["status": .string("cancelled")]))
      default: XCTFail("Unexpected request")
      }
    }
    let guide = try XCTUnwrap(setup(api))
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    guide.connect(.codex)
    try await waitFor { guide.error == "Try again" }
    XCTAssertEqual(guide.signIn?.verificationCode, "ABCD")
    guide.cancelSignIn()
    try await waitFor { !guide.busy }
    XCTAssertTrue(boundary.capturedRequests.contains { $0.url?.path.hasSuffix("/cancel") == true })
    XCTAssertNil(guide.signInProvider)
    XCTAssertNil(guide.signIn)
    XCTAssertFalse(guide.openApprovalPage())
    XCTAssertTrue(opened.isEmpty)
  }

  func testClosingDuringPreparationDoesNotReopenTheSheet() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    SyncURLProtocol.boundary.set { request in
      XCTAssertEqual(request.request.url?.path, "/api/me/3rd-party-subscriptions")
      request.reply(.object(["subscriptions": .array([])]))
    }
    let guide = try XCTUnwrap(setup(api))
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    guide.connect(.codex)
    XCTAssertEqual(guide.signInProvider, .codex)
    guide.cancelSignIn()
    try await waitFor { !guide.busy }
    XCTAssertNil(guide.signInProvider)
    XCTAssertNil(guide.signIn)
    XCTAssertNil(guide.error)
    XCTAssertTrue(opened.isEmpty)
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
    XCTAssertTrue(opened.isEmpty)
    browserAvailable = false
    XCTAssertFalse(guide.openApprovalPage())
    XCTAssertNotNil(guide.error)
    browserAvailable = true
    XCTAssertTrue(guide.openApprovalPage())
    XCTAssertNil(guide.error)
    XCTAssertEqual(opened.map(\.host), ["claude.com", "claude.com"])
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
    XCTAssertEqual(guide.status(.claude), .reconnect)
    XCTAssertNotNil(guide.error)
  }

  func testGoogleOnlySubmitsTheFullCallbackForThisSignIn() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    let callback = "http://localhost:51121/oauth-callback?"
    let valid = callback + "state=ours&code=approved"
    let boundary = SyncURLProtocol.boundary
    boundary.set { request in
      switch request.request.url!.path {
      case "/api/me/3rd-party-subscriptions":
        let complete = boundary.capturedRequests.contains {
          $0.url?.path.hasSuffix("/complete") == true
        }
        let account: JSONValue = .object([
          "id": .string(UUID().uuidString), "type": .string("antigravity"),
          "needsReconnect": .bool(false),
        ])
        request.reply(.object(["subscriptions": .array(complete ? [account] : [])]))
      case "/api/model-providers/antigravity/device-auth/sessions":
        request.reply(
          .object([
            "browserUrl": .string("https://accounts.google.com/o/oauth2/v2/auth?state=ours"),
            "sessionToken": .string("google-test"), "expiresIn": .number(60),
          ]))
      case "/api/model-providers/antigravity/device-auth/sessions/complete":
        XCTAssertEqual(boundary.capturedBodies.last?["authorizationCode"].string, valid)
        request.reply(.object(["status": .string("complete")]))
      default: XCTFail("Unexpected request")
      }
    }
    let guide = try XCTUnwrap(setup(api, google: true))
    guide.refreshSubscriptions()
    try await waitFor { !guide.busy }
    guide.connect(.google)
    try await waitFor { !guide.busy }
    for text in [
      "unrelated clipboard contents", callback + "state=other&code=approved",
      valid + "&state=ours", valid + "&code=another", callback + "state=ours&error=denied",
    ] {
      guide.submit(text)
      XCTAssertNotNil(guide.error)
      XCTAssertFalse(guide.busy)
    }
    XCTAssertEqual(boundary.capturedRequests.count, 2)
    guide.submit(valid)
    try await waitFor { !guide.busy }
    XCTAssertEqual(guide.status(.google), .connected)
    XCTAssertNil(guide.signInProvider)
    XCTAssertTrue(opened.isEmpty)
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
            "browserUrl": .string("https://accounts.google.com/o/oauth2/v2/auth?state=ours"),
            "sessionToken": .string("google-test"), "expiresIn": .number(60),
          ]))
      case "/api/model-providers/antigravity/device-auth/sessions/complete":
        request.reply(
          .object([
            "error": .object([
              "code": .string("ANTIGRAVITY_DEVICE_AUTH_SESSION_ENDED"),
              "message": .string("Session ended"),
            ])
          ]), status: 400)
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
    XCTAssertTrue(opened.isEmpty)
    guide.openApprovalPage()
    XCTAssertEqual(opened.map(\.host), ["accounts.google.com"])
    XCTAssertEqual(boundary.capturedBodies.last, .object(["mode": .string("add")]))
    guide.submit("http://localhost:51121/oauth-callback?state=ours&code=expired")
    try await waitFor { !guide.busy }
    XCTAssertEqual(guide.signInProvider, .google)
    XCTAssertNil(guide.signIn)
    XCTAssertNotNil(guide.error)
    guide.connect(.google)
    try await waitFor { !guide.busy }
    XCTAssertNotNil(guide.signIn)
    XCTAssertNil(guide.error)
    XCTAssertEqual(opened.count, 1)
    guide.cancelSignIn()
    try await waitFor { !guide.busy }
    XCTAssertTrue(
      boundary.capturedBodies.contains(.object(["sessionToken": .string("google-test")])))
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
    XCTAssertFalse(guide.openApprovalPage())
    XCTAssertTrue(opened.isEmpty)
    guide.cancelSignIn()
    try await waitFor { !guide.busy }
    guide.openOkou()
    XCTAssertEqual(opened, [platform])
  }

  private func checkProjectCreation(_ body: JSONValue) throws -> String {
    let id = try XCTUnwrap(body["id"].string)
    XCTAssertEqual(body["eventId"].string, id)
    let uuid = try XCTUnwrap(UUID(uuidString: id)).uuid
    XCTAssertEqual(uuid.6 >> 4, 7)
    XCTAssertEqual(uuid.8 >> 6, 2)
    let milliseconds = [uuid.0, uuid.1, uuid.2, uuid.3, uuid.4, uuid.5].reduce(Int64(0)) {
      ($0 << 8) | Int64($1)
    }
    XCTAssertEqual(Double(milliseconds) / 1000, Date.now.timeIntervalSince1970, accuracy: 300)
    return id
  }

  func testPendingImportWithSeparateIDsRetriesWithOneIdentityAcrossRelaunch() async throws {
    try await retryPendingImport(
      project: UUID().uuidString.lowercased(), event: UUID().uuidString.lowercased())
  }

  func testPendingImportRenewsAnExpiredIdentityBeforeRetrying() async throws {
    let expired = "01000000-0000-7000-8000-000000000001"
    try await retryPendingImport(project: expired, event: expired)
  }

  private func retryPendingImport(project: String, event: String) async throws {
    let (api, session) = syncTestAPI()
    defer {
      session.invalidateAndCancel()
      try? FileManager.default.removeItem(at: directory)
    }
    let boundary = SyncURLProtocol.boundary
    try Preferences(directory: directory).set(
      "desktopSetup",
      .object([
        "userId": .string("user"), "orgId": .string("org"), "path": .string(directory.path),
        "project": .string(project), "event": .string(event),
      ]))
    boundary.set { request in
      XCTAssertEqual(request.request.url?.path, "/api/projects")
      if request.request.httpMethod == "GET" {
        request.reply(.object(["projects": .array([])]))
      } else {
        XCTAssertEqual(request.request.httpMethod, "POST")
        if boundary.capturedRequests.filter({ $0.httpMethod == "POST" }).count == 1 {
          request.reply(
            .object([
              "error": .object(["code": .string("UNAVAILABLE"), "message": .string("Busy")])
            ]),
            status: 503)
        } else {
          request.reply(boundary.capturedBodies.last ?? .null, status: 201)
        }
      }
    }
    let resumed = try XCTUnwrap(setup(api))
    await resumed.importProject()
    XCTAssertNotNil(resumed.projectError)
    let first = try XCTUnwrap(boundary.capturedBodies.last)
    let id = try checkProjectCreation(first)
    XCTAssertEqual(first["path"].string, directory.path)
    XCTAssertEqual(first["connectionId"].string, host)
    resumed.stop()

    let retry = try XCTUnwrap(setup(api))
    await retry.importProject()
    retry.openOkou()
    XCTAssertEqual(boundary.capturedBodies.last, first)
    XCTAssertEqual(opened.last?.path, "/projects/\(id)")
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
    guide.selectFolder(folder)
    guide.stop()
    let other = try XCTUnwrap(setup(api, org: "other"))
    XCTAssertNil(other.folder)
    let resumed = try XCTUnwrap(setup(api))
    XCTAssertEqual(resumed.folder?.path, folder.path)
    online = false
    await resumed.importProject()
    resumed.openOkou()
    XCTAssertTrue(opened.isEmpty)
    online = true
    await resumed.importProject()
    XCTAssertTrue(resumed.imported)
    browserAvailable = false
    resumed.openOkou()
    XCTAssertNotNil(resumed.projectError)
    let id = try checkProjectCreation(XCTUnwrap(boundary.capturedBodies.last))
    resumed.stop()
    let retry = try XCTUnwrap(setup(api))
    browserAvailable = true
    await retry.importProject()
    retry.openOkou()
    XCTAssertEqual(opened.last?.path, "/projects/\(id)")
    XCTAssertEqual(boundary.capturedRequests.map(\.httpMethod), ["GET", "POST", "GET"])
    XCTAssertTrue(retry.finished)
    XCTAssertNil(try setup(api))
  }
}

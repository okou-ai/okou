import CCState
import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ComposerConnectorPermissionTests: XCTestCase {
  func testEditsAndResetStayLocalUntilApplyAndClosingDiscardsThem() async throws {
    let server = PermissionEditorFixture()
    let composer = makeComposer(server.http)
    defer { composer.close() }
    let resources = try open(composer)
    await resources.apply(.allow("mail.send"))
    let staged = try await resources.store.get(resources.page).value
    XCTAssertEqual(staged.policy(for: "mail.send"), .allow)
    XCTAssertTrue(staged.state.grants.isEmpty)
    XCTAssertTrue(server.writes.isEmpty)
    await resources.apply(.reset)
    let reset = try await resources.store.get(resources.page).value
    XCTAssertEqual(reset.policy(for: "mail.send"), .ask)
    XCTAssertTrue(server.writes.isEmpty)
    composer.closePermissions()
    let reopened = try open(composer)
    XCTAssertFalse(try reopened.store.get(reopened.controls).hasChanges)
    await reopened.apply(.denyGroup(["mail.read", "mail.send"]))
    XCTAssertTrue(server.writes.isEmpty)
    let saved = await reopened.save()
    XCTAssertTrue(saved)
    XCTAssertEqual(server.writes.count, 1)
    let confirmed = try await reopened.store.get(reopened.page).value
    XCTAssertTrue(confirmed.state.grants.allSatisfy { $0.action == .deny && $0.expiresAt == nil })
    XCTAssertEqual(confirmed.state.grants.map(\.permission).sorted(), ["mail.read", "mail.send"])
    XCTAssertFalse(try reopened.store.get(reopened.controls).hasChanges)
  }

  func testToolResetOnlySavesNewExceptions() async throws {
    let server = PermissionEditorFixture()
    server.switchToTools()
    let composer = makeComposer(server.http)
    defer { composer.close() }
    let resources = try open(composer)
    let page = try await resources.store.get(resources.page).value
    XCTAssertFalse(page.state.metadata.contains("__unknown__"))
    await resources.apply(.reset)
    await resources.apply(.allow("trash_message"))
    let saved = await resources.save()
    XCTAssertTrue(saved)
    let request = try XCTUnwrap(server.writes.first)
    let body = try JSONDecoder().decode(
      PermissionEditorFixture.Write.self, from: chatRequestBody(request))
    XCTAssertEqual(body.mode, "replace")
    XCTAssertEqual(body.grants.map(\.permission), ["trash_message"])
    XCTAssertEqual(body.grants.map(\.expiresIn), ["1h"])
  }

  func testRetryAfterRemoteResetKeepsOnlyEditsToRemainingTools() async throws {
    let server = PermissionEditorFixture()
    server.switchToTools()
    let composer = makeComposer(server.http)
    defer { composer.close() }
    let resources = try open(composer)
    await resources.apply(.deny("create_filter"))
    await resources.apply(.allow("trash_message"))
    server.state.withLock {
      $0.grants = [:]
      $0.detail =
        #"{"permissions":{"connectorSlug":"gmail","label":"Gmail","icon":{"url":"https://icons.example.invalid/gmail.svg","invertInDarkMode":false},"supportsUnknownEndpoints":false,"permissionCount":1,"permissions":[{"name":"trash_message"}],"categories":null,"defaultPolicy":{"permissionDefault":"deny","unknownPolicy":"deny"}}}"#
    }
    let rejected = await resources.save()
    XCTAssertFalse(rejected)
    await resources.retry()
    XCTAssertEqual(server.writes.count, 1)
    let page = try await resources.store.get(resources.page).value
    XCTAssertFalse(page.state.metadata.contains("create_filter"))
    XCTAssertEqual(Array(page.draft.edits.keys), ["trash_message"])
    let saved = await resources.save()
    XCTAssertTrue(saved)
    XCTAssertEqual(server.writes.count, 2)
    let request = try XCTUnwrap(server.writes.last)
    let body = try JSONDecoder().decode(
      PermissionEditorFixture.Write.self, from: chatRequestBody(request))
    XCTAssertEqual(body.mode, "patch")
    XCTAssertEqual(body.grants.map(\.permission), ["trash_message"])
  }

  func testAlwaysAllowPersistsWithoutExpiration() async throws {
    let server = PermissionEditorFixture()
    let composer = makeComposer(server.http)
    defer { composer.close() }
    let resources = try open(composer)
    resources.update(duration: "always")
    await resources.apply(.allow("mail.send"))
    _ = await resources.save()
    let value = try await resources.store.get(resources.page).value
    XCTAssertEqual(value.state.grants.first?.permission, "mail.send")
    XCTAssertNil(value.state.grants.first?.expiresAt)
    let request = try XCTUnwrap(server.writes.first)
    XCTAssertEqual(request.url?.path, "/api/connector-permissions")
    let body = try JSONDecoder().decode(
      PermissionEditorFixture.Write.self, from: chatRequestBody(request))
    XCTAssertEqual(body.target.kind, "builtin")
    XCTAssertEqual(body.target.connectorSlug, "gmail")
    XCTAssertEqual(body.grants.map(\.expiresIn), ["always"])
    XCTAssertEqual(server.writes.count, 1)
  }

  func testRejectedWriteRequiresReadbackBeforeAnotherChangeAndDoesNotReplay() async throws {
    let server = PermissionEditorFixture()
    server.state.withLock { $0.writeStatus = 403 }
    let composer = makeComposer(server.http)
    defer { composer.close() }
    let resources = try open(composer)
    await resources.apply(.allow("mail.send"))
    _ = await resources.save()
    XCTAssertFalse(composer.canSend)
    let controls = try resources.store.get(resources.controls)
    XCTAssertTrue(controls.confirmationFailure?.contains("Permission change rejected") == true)
    await resources.apply(.allow("mail.send"))
    _ = await resources.save()
    XCTAssertEqual(server.writes.count, 1)
    server.state.withLock { $0.writeStatus = 200 }
    await resources.retry()
    XCTAssertTrue(composer.canSend)
    XCTAssertNil(try resources.store.get(resources.controls).confirmationFailure)
    XCTAssertTrue(try resources.store.get(resources.controls).hasChanges)
    _ = await resources.save()
    let value = try await resources.store.get(resources.page).value
    XCTAssertEqual(value.state.grants.map(\.permission), ["mail.send"])
    XCTAssertEqual(value.state.grants.map(\.action), [.allow])
    XCTAssertEqual(server.writes.count, 2)
  }

  func testLostWriteResponseReconcilesWithoutRepeatingThePermissionChange() async throws {
    let server = PermissionEditorFixture()
    server.state.withLock { $0.loseWriteResponse = true }
    let composer = makeComposer(server.http)
    defer { composer.close() }
    let resources = try open(composer)
    await resources.apply(.deny("mail.send"))
    _ = await resources.save()
    let value = try await resources.store.get(resources.page).value
    XCTAssertEqual(value.state.grants.map(\.permission), ["mail.send"])
    XCTAssertEqual(value.state.grants.map(\.action), [.deny])
    XCTAssertNil(value.state.grants.first?.expiresAt)
    XCTAssertTrue(composer.canSend)
    XCTAssertEqual(server.writes.count, 1)
  }

  func testRetiredEditorCancelsOriginalHTTPAndCannotPublishOrWriteForTheNewEditor() async throws {
    let gate = HTTPResponseGate()
    let started = expectation(description: "Permission read reached HTTP")
    let cancelled = expectation(description: "Original permission HTTP cancelled")
    let hold = Mutex(true)
    let server = PermissionEditorFixture { request in
      if request.url?.path == "/api/connector-catalog/gmail/permissions",
        hold.withLock({ value in
          let previous = value
          value = false
          return previous
        })
      {
        await gate.wait(started: started, cancelled: cancelled)
      }
    }
    let composer = makeComposer(server.http)
    defer {
      composer.close()
      gate.open()
    }
    let resources = try open(composer)
    let pending = try own(resources.store.get(resources.page))
    await fulfillment(of: [started], timeout: 3)
    composer.closePermissions()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    if case .success = await pending.result {
      XCTFail("A retired editor published old permissions")
    }
    await resources.apply(.allow("mail.send"))
    _ = await resources.save()
    XCTAssertTrue(server.writes.isEmpty)
    composer.openPermissions(slug: "gmail", label: "Gmail")
    let next = try XCTUnwrap(composer.permissions)
    await next.apply(.deny("mail.read"))
    _ = await next.save()
    let request = try XCTUnwrap(server.writes.first)
    let body = try JSONDecoder().decode(
      PermissionEditorFixture.Write.self, from: chatRequestBody(request))
    XCTAssertEqual(body.target.connectorSlug, "gmail")
    XCTAssertEqual(body.grants.first?.permission, "mail.read")
    XCTAssertEqual(body.grants.first?.action, "deny")
  }

  private func makeComposer(_ fixture: ChatHTTPFixture) -> ComposerConnectorStore {
    let composer = ComposerConnectorStore(
      service: ChatComposerAccess(client: fixture.client),
      authorizationService: ChatConnectorService(client: fixture.client), webURL: fixture.baseURL,
      graph: makeTestWorkspaceGraph(), didFail: { _ in })
    return composer
  }

  private func open(_ composer: ComposerConnectorStore) throws
    -> ComposerConnectorPermissionResources
  {
    composer.openPermissions(slug: "gmail", label: "Gmail")
    return try XCTUnwrap(composer.permissions)
  }

  private func own<Value: Sendable>(_ task: Task<Value, Error>) -> Task<Value, Error> {
    addTeardownBlock {
      task.cancel()
      _ = await task.result
    }
    return task
  }
}

/// The real permission and composer HTTP contracts; no application-owned state is mocked.
final class PermissionEditorFixture: Sendable {
  struct Edit: Codable, Sendable {
    let permission: String
    let action: String
    let expiresIn: String?
  }
  struct Target: Decodable, Sendable {
    let kind: String
    let connectorSlug: String
  }
  struct Write: Decodable, Sendable {
    let target: Target
    let mode: String
    let grants: [Edit]
  }
  struct State: Sendable {
    var detail = PermissionEditorFixture.metadata
    var writeStatus = 200
    var loseWriteResponse = false
    var grants: [String: Edit] = [:]
    var expirations: [String: String] = [:]
    var requests: [URLRequest] = []
  }
  final class ServerState: Sendable {
    private let storage = Mutex(State())
    func withLock<T>(_ operation: (inout State) throws -> T) rethrows -> T {
      try storage.withLock { try operation(&$0) }
    }
  }
  let state: ServerState
  let http: ChatHTTPFixture
  var writes: [URLRequest] { state.withLock { $0.requests.filter { $0.httpMethod == "PUT" } } }
  func requests(path: String) -> [URLRequest] {
    state.withLock { $0.requests.filter { $0.url?.path == path } }
  }

  func switchToTools() {
    state.withLock {
      $0.detail =
        #"{"permissions":{"connectorSlug":"gmail","label":"Gmail","icon":{"url":"https://icons.example.invalid/gmail.svg","invertInDarkMode":false},"supportsUnknownEndpoints":false,"permissionCount":2,"permissions":[{"name":"trash_message"},{"name":"create_filter"}],"categories":null,"defaultPolicy":{"permissionDefault":"deny","unknownPolicy":"deny"}}}"#
      $0.grants["create_filter"] = Edit(
        permission: "create_filter", action: "allow", expiresIn: "always")
    }
  }

  init(before: @escaping @Sendable (URLRequest) async -> Void = { _ in }) {
    let state = ServerState()
    self.state = state
    http = ChatHTTPFixture.api { request in
      let path = request.url!.path
      let write: Write?
      if matchesChatRequest(request, method: "PUT", path: "/api/connector-permissions") {
        guard let body = try? JSONDecoder().decode(Write.self, from: chatRequestBody(request)),
          body.target.kind == "builtin", body.target.connectorSlug == "gmail",
          Set(body.grants.map(\.permission)).count == body.grants.count
        else { throw URLError(.unsupportedURL) }
        write = body
      } else {
        let permissionRead = matchesChatRequest(
          request, method: "GET", path: "/api/connector-permissions",
          query: ["kind": "builtin", "connectorSlug": "gmail"])
        let reads = [
          "/api/connector-catalog/discovery", "/api/connector-catalog/gmail/permissions",
          "/api/connector-account-access", "/api/remotes/overview"
        ]
        guard
          permissionRead
            || reads.contains(where: { matchesChatRequest(request, method: "GET", path: $0) })
        else { throw URLError(.unsupportedURL) }
        write = nil
      }
      await before(request)
      try Task.checkCancellation()
      return try state.withLock { value in
        value.requests.append(request)
        if let body = write {
          let detail = try JSONDecoder().decode(
            [String: ChatPermissionMetadata].self, from: Data(value.detail.utf8))
          guard let metadata = detail["permissions"] else { throw URLError(.unsupportedURL) }
          guard body.grants.allSatisfy({ metadata.contains($0.permission) }) else {
            return ChatHTTPResponse(
              status: 400,
              body: #"{"error":{"code":"BAD_REQUEST","message":"Unknown connector permission"}}"#)
          }
          if value.writeStatus != 200 {
            return ChatHTTPResponse(
              status: value.writeStatus,
              errorCode: "FORBIDDEN", message: "Permission change rejected")
          }
          if body.mode == "replace" {
            value.grants = [:]
            value.expirations = [:]
          }
          for edit in body.grants {
            value.grants[edit.permission] = edit
            let seconds: [String: TimeInterval] = ["1h": 3600, "24h": 86400, "7d": 604800]
            if edit.action == "allow", let duration = edit.expiresIn,
              let interval = seconds[duration]
            {
              value.expirations[edit.permission] = Date.now.addingTimeInterval(interval).formatted(
                .iso8601)
            } else {
              value.expirations[edit.permission] = nil
            }
          }
          if value.loseWriteResponse {
            value.loseWriteResponse = false
            throw URLError(.networkConnectionLost)
          }
          return ChatHTTPResponse(body: try Self.grants(value))
        }
        guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
        switch path {
        case "/api/connector-catalog/discovery":
          return ChatHTTPResponse(body: Self.catalog)
        case "/api/connector-catalog/gmail/permissions":
          return ChatHTTPResponse(body: value.detail)
        case "/api/connector-permissions":
          return ChatHTTPResponse(body: try Self.grants(value))
        case "/api/connector-account-access":
          return ChatHTTPResponse(body: "[]")
        case "/api/remotes/overview":
          return ChatHTTPResponse(
            body:
              #"{"computerUseHosts":[],"cloudBrowserAvailable":true,"cloudBrowserEnabledByDefault":false,"sshHosts":[],"vncHosts":[]}"#
          )
        default:
          throw URLError(.unsupportedURL)
        }
      }
    }
  }

  private static func grants(_ state: State) throws -> String {
    let grants: [[String: Any]] = state.grants.keys.sorted().compactMap { name in
      guard let edit = state.grants[name] else { return nil }
      return [
        "permission": edit.permission, "action": edit.action,
        "expiresAt": state.expirations[edit.permission].map { $0 as Any } ?? NSNull()
      ]
    }
    let body: [String: Any] = [
      "target": ["kind": "builtin", "connectorSlug": "gmail"], "grants": grants
    ]
    return try JSONSerialization.string(withJSONObject: body)
  }

  static let catalog =
    #"{"connectors":[{"slug":"gmail","label":"Gmail","description":"Email and calendar for your work","category":"communication-collaboration","authMethods":[{"id":"oauth","label":"Google","grantKind":"oauth","manualFields":[],"startOptions":[]}],"permissionSummary":{"hasPermissions":true}}],"totalConnectorCount":1,"categoryConnectorCounts":{"communication-collaboration":1}}"#

  static let metadata = """
    {"permissions":{"connectorSlug":"gmail","label":"Gmail","permissionCount":3,
     "icon":{"url":"https://icons.example.invalid/gmail.svg","invertInDarkMode":false},
     "permissions":[{"name":"mail.read","description":"Read your mail"},
                    {"name":"mail.send","description":"Send email from your account"},
                    {"name":"calendar.list","description":"List calendar events"}],
     "defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"},
     "categories":{"categories":{"mail.read":"Mail","mail.send":"Mail","calendar.list":"Calendar"},
                   "displayOrder":["Mail","Calendar"]}}}
    """
}

import Foundation
import XCTest

@testable import OkouCore

@MainActor
private final class SessionBoundary: DesktopSessionSource {
  var snapshot: DesktopSessionSnapshot
  var tokenRead: (@MainActor (Bool) async throws -> String?)?
  var refreshClient: (@MainActor () async throws -> Void)?
  private var continuation: AsyncStream<DesktopSessionSnapshot>.Continuation?

  init(_ snapshot: DesktopSessionSnapshot = signedInSnapshot()) { self.snapshot = snapshot }
  func updates() -> AsyncStream<DesktopSessionSnapshot> {
    let stream = AsyncStream<DesktopSessionSnapshot>.makeStream()
    continuation = stream.continuation
    continuation?.yield(snapshot)
    return stream.stream
  }
  func change(_ value: DesktopSessionSnapshot) {
    snapshot = value
    continuation?.yield(value)
  }
  func token(forceRefresh: Bool) async throws -> String? {
    if let tokenRead { return try await tokenRead(forceRefresh) }
    guard snapshot.active, let identity = snapshot.identity else { return nil }
    return identity.organizationId == "org_b" ? "token-b" : "token-a"
  }
  func refresh() async throws { try await refreshClient?() }
  func stop() {
    continuation?.finish()
    continuation = nil
  }
}

private func signedInSnapshot(
  org: String = "org_a", name: String? = "Workspace A", active: Bool = true, expiresAt: Date? = nil
) -> DesktopSessionSnapshot {
  DesktopSessionSnapshot(
    loaded: true, active: active,
    identity: DesktopSessionIdentity(userId: "user_a", sessionId: "session_a", organizationId: org),
    email: "member@example.test", organizationName: name, expiresAt: expiresAt)
}

private final class SessionHTTPBoundary: @unchecked Sendable {
  private let lock = NSLock()
  private var requests: [URLRequest] = []
  private var handler: (@Sendable (SessionURLProtocol) -> Void)?
  func set(_ handler: @escaping @Sendable (SessionURLProtocol) -> Void) {
    lock.withLock {
      self.handler = handler
      requests = []
    }
  }
  func serve(_ connection: SessionURLProtocol) {
    let handler = lock.withLock {
      requests.append(connection.request)
      return self.handler
    }
    handler?(connection)
  }
  func count(_ path: String) -> Int {
    lock.withLock { requests.filter { $0.url?.path == path }.count }
  }
  var captured: [URLRequest] { lock.withLock { requests } }
}

private final class SessionURLProtocol: URLProtocol, @unchecked Sendable {
  static let boundary = SessionHTTPBoundary()
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func startLoading() { Self.boundary.serve(self) }
  override func stopLoading() {}
  var body: JSONValue {
    if let data = request.httpBody { return try! JSONDecoder().decode(JSONValue.self, from: data) }
    guard let stream = request.httpBodyStream else { return .null }
    stream.open()
    defer { stream.close() }
    var bytes = [UInt8](repeating: 0, count: 4096)
    var data = Data()
    while stream.hasBytesAvailable {
      let count = stream.read(&bytes, maxLength: bytes.count)
      if count <= 0 { break }
      data.append(contentsOf: bytes.prefix(count))
    }
    return try! JSONDecoder().decode(JSONValue.self, from: data)
  }
  func reply(_ body: JSONValue, status: Int = 200) {
    replyData(try! JSONEncoder().encode(body), status: status)
  }
  func replyData(_ data: Data, status: Int, headers: [String: String] = [:]) {
    let response = HTTPURLResponse(
      url: request.url!, statusCode: status, httpVersion: "HTTP/1.1",
      headerFields: ["Content-Type": "application/json"].merging(headers) { _, value in value })!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: data)
    client?.urlProtocolDidFinishLoading(self)
  }
}

private func replySessionRequest(_ connection: SessionURLProtocol) {
  let org =
    connection.request.value(forHTTPHeaderField: "Authorization") == "Bearer token-b"
    ? "org_b" : "org_a"
  switch connection.request.url!.path {
  case "/api/auth/me":
    connection.reply(
      .object([
        "userId": .string("user_a"), "sessionId": .string("session_a"), "orgId": .string(org),
        "email": .string("member@example.test"),
      ]))
  case "/api/org":
    connection.reply(
      .object([
        "id": .string(org), "name": .string("Loaded workspace"), "role": .string("member"),
        "tier": .string("pro"), "computerLimit": .number(5),
      ]))
  case "/api/feature-switches/enabled":
    connection.reply(
      .object([
        "enabled": .array(org == "org_a"
          ? [
            .string("_debug"), .string("okouChromeExtension"),
            .string("desktopComputers"), .string("desktopWebChat"),
            .string("desktopApprovalPopup"),
          ]
          : []),
      ]))
  default: XCTFail("Unexpected HTTP request: \(connection.request.url!.path)")
  }
}

@MainActor
private final class SessionView {
  var state = DesktopSessionState()
  var conditions: [(String, (DesktopSessionState) -> Bool, XCTestExpectation)] = []
  private var delivered: Set<String> = []
  func apply(_ state: DesktopSessionState) {
    self.state = state
    for (id, condition, expectation) in conditions where !delivered.contains(id) {
      if condition(state) {
        delivered.insert(id)
        expectation.fulfill()
      }
    }
  }
}

private func sessionTestAPI() -> (APIClient, URLSession) {
  let configuration = URLSessionConfiguration.ephemeral
  configuration.protocolClasses = [SessionURLProtocol.self]
  let session = URLSession(configuration: configuration)
  return (
    APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.52.2", session: session),
    session
  )
}

final class DesktopSessionTests: XCTestCase, @unchecked Sendable {
  func testChatResumesOnlyTheLastVerifiedNativeSessionAndWorkspace() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let owner = try XCTUnwrap(signedInSnapshot().identity)
    let preferences = try Preferences(directory: directory)
    XCTAssertFalse(preferences.canResumeChat(for: owner))
    try preferences.setChatSession(owner)

    let reopened = try Preferences(directory: directory)
    XCTAssertTrue(reopened.canResumeChat(for: owner))
    for other in [
      DesktopSessionIdentity(userId: "user_b", sessionId: "session_a", organizationId: "org_a"),
      DesktopSessionIdentity(userId: "user_a", sessionId: "session_b", organizationId: "org_a"),
      DesktopSessionIdentity(userId: "user_a", sessionId: "session_a", organizationId: "org_b"),
    ] {
      XCTAssertFalse(reopened.canResumeChat(for: other))
    }
    try reopened.setChatSession(nil)
    XCTAssertFalse(try Preferences(directory: directory).canResumeChat(for: owner))
  }

  func testChatAccountRequestsRequireOneCurrentWorkspaceAndAnExplicitSwitchTarget() {
    let change = #"{"action":"switchWorkspace","currentOrgId":"org_A","organizationId":"org_B"}"#
    let request = DesktopChatRequest.parse(change)
    XCTAssertEqual(request?.action, .switchWorkspace)
    XCTAssertEqual(request?.currentOrgId, "org_A")
    XCTAssertEqual(request?.organizationId, "org_B")
    for invalid in ["org_A", "org_", "user_B", "../org_B", "org_" + String(repeating: "a", count: 65)] {
      XCTAssertNil(DesktopChatRequest.parse(change.replacingOccurrences(of: "org_B", with: invalid)))
    }
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"switchWorkspace","currentOrgId":"org_A"}"#))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"switchWorkspace","organizationId":"org_B"}"#))
    XCTAssertNil(DesktopChatRequest.parse(change.replacingOccurrences(of: "switchWorkspace", with: "signOut")))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"logs","currentOrgId":"org_A"}"#))
    XCTAssertEqual(DesktopChatRequest.parse(#"{"action":"signOut","currentOrgId":"org_A"}"#)?.action, .signOut)
  }

  func testConnectorReturnsRequireTheExactAppAttemptAndTicket() throws {
    let attempt = "8811e9e3-91d2-4d3f-8ef2-b6b3fc03d097"
    let ticket = String(repeating: "x", count: 43)
    for id in ["ai.okou.desktop", "ai.okou.desktop.dev"] {
      let path = "\(id)://connector-authorization/\(attempt)"
      let address = "\(path)#ticket=\(ticket)"
      let url = try XCTUnwrap(URL(string: address))
      let result = try XCTUnwrap(DesktopConnectorReturn(url, bundleIdentifier: id))
      XCTAssertEqual(result.attemptId, attempt)
      XCTAssertEqual(result.ticket, ticket)
      XCTAssertNil(DesktopConnectorReturn(url, bundleIdentifier: "ai.okou.ios"))
      for invalid in [
        "\(path)?ticket=\(ticket)", "\(path)#ticket=bad", "\(address)&extra=true",
        "\(id)://connector-authorization/not-an-id#ticket=\(ticket)",
        "\(id)://other/\(attempt)#ticket=\(ticket)",
      ] {
        let malformed = try XCTUnwrap(URL(string: invalid))
        XCTAssertNil(DesktopConnectorReturn(malformed, bundleIdentifier: id))
      }
    }
  }

  func testAgentWindowRequiresANamedSessionOnOneComputer() {
    let id = UUID().uuidString
    func request(_ name: String, action: String = "agent") -> DesktopChatRequest? {
      DesktopChatRequest.parse(
        #"{"action":"\#(action)","deviceId":"\#(id)","agentName":"\#(name)"}"#)
    }
    XCTAssertEqual(request("my_repo-2")?.agentName, "my_repo-2")
    XCTAssertNil(request("t7"))
    XCTAssertNil(request("t1b"))
    XCTAssertNil(request("a/b"))
    XCTAssertNil(request("one", action: "terminal"))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"agent","deviceId":"\#(id)"}"#))
  }

  func testChatBridgeOnlyAcceptsNamedPanelsAndExplicitViewerTargets() {
    XCTAssertEqual(DesktopChatRequest.parse(#"{"action":"logs"}"#)?.action, .logs)
    XCTAssertEqual(DesktopChatRequest.parse(#"{"action":"accessMenu"}"#)?.action, .accessMenu)
    let id = UUID().uuidString
    let session = UUID().uuidString
    let terminal = #"{"action":"terminal","deviceId":"\#(id)","sessionId":"\#(session)"}"#
    XCTAssertEqual(DesktopChatRequest.parse(terminal)?.sessionId, session)
    XCTAssertNil(DesktopChatRequest.parse(terminal.replacingOccurrences(of: session, with: "invalid")))
    XCTAssertNil(DesktopChatRequest.parse(terminal.replacingOccurrences(of: "terminal", with: "desktop")))
    for action in ["desktop", "terminal"] {
      XCTAssertEqual(
        DesktopChatRequest.parse(#"{"action":"\#(action)","deviceId":"\#(id)"}"#)?.deviceId, id)
      XCTAssertNil(DesktopChatRequest.parse(#"{"action":"\#(action)"}"#))
    }
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"desktop","deviceId":"../file"}"#))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"settings","deviceId":"\#(id)"}"#))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"grant"}"#))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"signOut"}"#))
  }

  func testChatSettingsRequireTheRightProfileAndABoundedName() {
    let id = "95460738-d1e0-443c-935b-47bdeedb4926"
    let name = String(repeating: "🎾", count: 40)
    let save = #"{"action":"saveChromeName","profileId":"\#(id)","profileName":"\#(name)"}"#
    XCTAssertEqual(DesktopChatRequest.parse(save)?.profileName, name)
    for invalid in ["", "  ", "a\\nb", name + "x"] {
      XCTAssertNil(DesktopChatRequest.parse(save.replacingOccurrences(of: name, with: invalid)))
    }
    XCTAssertNil(DesktopChatRequest.parse(save.replacingOccurrences(of: id, with: "Work")))
    XCTAssertNil(DesktopChatRequest.parse(save.replacingOccurrences(of: "saveChromeName", with: "stopChromeProfile")))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"saveChromeName","profileId":"\#(id)"}"#))
    XCTAssertNil(DesktopChatRequest.parse(#"{"action":"stopChromeProfile"}"#))
    let stop = #"{"action":"stopChromeProfile","profileId":"\#(id)"}"#
    XCTAssertEqual(DesktopChatRequest.parse(stop)?.profileId, id)
    XCTAssertNil(DesktopChatRequest.parse(stop.replacingOccurrences(of: id, with: "Work")))
    XCTAssertNil(DesktopChatRequest.parse(stop.replacingOccurrences(of: "profileId", with: "deviceId")))
    for action in ["goOnline", "stopAllChrome", "revealChrome"] {
      XCTAssertEqual(DesktopChatRequest.parse(#"{"action":"\#(action)"}"#)?.action.rawValue, action)
      XCTAssertNil(DesktopChatRequest.parse(stop.replacingOccurrences(of: "stopChromeProfile", with: action)))
    }
  }

  @MainActor
  func testDesktopFeaturesFollowLabChangesWithoutChangingHostAccess() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let view = SessionView()
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api,
      stopHost: { XCTFail("Changing Lab switches must not stop the host") }, onChange: view.apply)
    XCTAssertFalse(view.state.computersAvailable)
    XCTAssertFalse(view.state.approvalPopupAvailable)
    XCTAssertFalse(view.state.chromeAvailable)
    XCTAssertNil(view.state.webChatIdentity)
    await coordinator.start()
    XCTAssertTrue(view.state.computersAvailable)
    XCTAssertTrue(view.state.approvalPopupAvailable)
    XCTAssertTrue(view.state.chromeAvailable)
    XCTAssertEqual(view.state.webChatIdentity?.organizationId, "org_a")

    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/feature-switches/enabled" {
        connection.reply(.object(["enabled": .array([.string("computers"), .string("_debug")])]))
      } else {
        replySessionRequest(connection)
      }
    }
    await coordinator.synchronize()
    XCTAssertEqual(view.state.destination, .status)
    XCTAssertFalse(view.state.computersAvailable)
    XCTAssertFalse(view.state.approvalPopupAvailable)
    XCTAssertFalse(view.state.chromeAvailable)
    XCTAssertNil(view.state.webChatIdentity)
    XCTAssertTrue(view.state.developerToolsAvailable)
    XCTAssertTrue(view.state.canAuthenticateHost)
    let token = try await coordinator.token(forceRefresh: false)
    XCTAssertEqual(token, "token-a")

    let renamed = expectation(description: "The workspace name updates with Chrome disabled")
    view.conditions = [("renamed", { $0.organizationName == "Renamed" }, renamed)]
    source.change(signedInSnapshot(name: "Renamed"))
    await fulfillment(of: [renamed], timeout: 1)
    XCTAssertFalse(view.state.chromeAvailable)

    SessionURLProtocol.boundary.set(replySessionRequest)
    await coordinator.synchronize()
    XCTAssertTrue(view.state.computersAvailable)
    XCTAssertTrue(view.state.approvalPopupAvailable)
    XCTAssertTrue(view.state.chromeAvailable)
    XCTAssertEqual(view.state.webChatIdentity?.organizationId, "org_a")
    await coordinator.stop()
  }

  @MainActor
  func testNativeSignInWaitsForDismissalBeforeOpeningTheVerifiedWorkspace() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary(DesktopSessionSnapshot(loaded: true, active: false, identity: nil))
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()

    // A cancelled sign-in can leave an unfinished session in the SDK.
    try await coordinator.transition { source.change(signedInSnapshot(active: false)) }
    XCTAssertEqual(coordinator.state.destination, .signIn)

    try await coordinator.transition {
      source.change(signedInSnapshot())
      // The OAuth return activates the app while Clerk still owns the sheet.
      await coordinator.synchronize()
      XCTAssertEqual(coordinator.state.destination, .signIn)
      XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 0)
    }
    XCTAssertEqual(coordinator.state.webChatIdentity?.organizationId, "org_a")
    XCTAssertTrue(coordinator.state.canAuthenticateHost)
    await coordinator.stop()
  }

  @MainActor
  func testSignInWithoutAWorkspaceWaitsForSelectionBeforeReadingSwitches() async throws {
    SessionURLProtocol.boundary.set { connection in
      XCTAssertEqual(connection.request.url?.path, "/api/auth/me")
      connection.reply(.object([
        "userId": .string("user_a"), "sessionId": .string("session_a"), "orgId": .null,
        "email": .string("member@example.test"),
      ]))
    }
    let source = SessionBoundary(DesktopSessionSnapshot(
      loaded: true, active: true,
      identity: DesktopSessionIdentity(userId: "user_a", sessionId: "session_a", organizationId: nil)))
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    XCTAssertEqual(coordinator.state.destination, .workspace)

    SessionURLProtocol.boundary.set(replySessionRequest)
    try await coordinator.transition { source.change(signedInSnapshot()) }
    XCTAssertEqual(coordinator.state.webChatIdentity?.organizationId, "org_a")
    await coordinator.stop()
  }

  @MainActor
  func testWelcomeWaitsForTheFirstSwitchResponseAfterWorkspaceVerification() async {
    let pending = PendingSessionResponse()
    let requested = expectation(description: "Reading the selected workspace's switches")
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/feature-switches/enabled" {
        pending.hold(connection)
        requested.fulfill()
      } else {
        replySessionRequest(connection)
      }
    }
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let view = SessionView()
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: view.apply)
    let launch = Task { await coordinator.start() }
    await fulfillment(of: [requested], timeout: 1)
    let renamed = expectation(description: "An SDK update publishes the verified identity")
    view.conditions = [("renamed", { $0.organizationName == "Renamed" }, renamed)]
    source.change(signedInSnapshot(name: "Renamed"))
    await fulfillment(of: [renamed], timeout: 1)
    XCTAssertEqual(view.state.destination, .connecting)
    pending.reply()
    await launch.value
    XCTAssertEqual(view.state.destination, .chat)
    await coordinator.stop()
  }

  @MainActor
  func testChatFailureBeforeClerkObservationReturnsExpiredSessionToSignIn() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary(signedInSnapshot(expiresAt: .distantFuture))
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    var retirements = 0
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: { retirements += 1 }, onChange: { _ in })
    await coordinator.start()
    let owner = try XCTUnwrap(coordinator.state.webChatIdentity)

    // The pipe reports the failure first. No auth event has arrived and status is still active.
    source.snapshot = signedInSnapshot(expiresAt: .distantPast)
    source.refreshClient = { XCTFail("An expired session must not wait for the network") }
    let recovery = await coordinator.recoverChatSession(for: owner, allowRetry: true)
    XCTAssertEqual(recovery, .ignore)
    XCTAssertEqual(coordinator.state.destination, .signIn)
    XCTAssertNil(coordinator.state.error)
    XCTAssertFalse(coordinator.state.canAuthenticateHost)
    await coordinator.synchronize()
    XCTAssertEqual(retirements, 1)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 1)
    await coordinator.stop()
  }

  @MainActor
  func testChatTransferRechecksNativeSessionBeforeShowingFailure() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    let owner = try XCTUnwrap(coordinator.state.webChatIdentity)
    source.refreshClient = { source.snapshot = signedInSnapshot(active: false) }
    let recovery = await coordinator.recoverChatSession(for: owner, allowRetry: false)
    XCTAssertEqual(recovery, .ignore)
    XCTAssertEqual(coordinator.state.destination, .signIn)
    XCTAssertNil(coordinator.state.webChatIdentity)
    await coordinator.stop()
  }

  @MainActor
  func testSessionExpiringDuringChatRecoveryCannotSendOrReopen() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    let owner = try XCTUnwrap(coordinator.state.webChatIdentity)
    source.tokenRead = { _ in
      source.snapshot = signedInSnapshot(expiresAt: .distantPast)
      return "token-a"
    }
    let recovery = await coordinator.recoverChatSession(for: owner, allowRetry: true)
    XCTAssertEqual(recovery, .ignore)
    XCTAssertEqual(coordinator.state.destination, .signIn)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 1)
    await coordinator.stop()
  }

  @MainActor
  func testWebSessionCanReopenOnceOnlyForTheSameVerifiedNativeOwner() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    let owner = try XCTUnwrap(coordinator.state.webChatIdentity)
    let first = await coordinator.recoverChatSession(for: owner, allowRetry: true)
    XCTAssertEqual(first, .reopen)
    let second = await coordinator.recoverChatSession(for: owner, allowRetry: false)
    XCTAssertEqual(second, .showFailure)
    XCTAssertEqual(coordinator.state.webChatIdentity, owner)

    source.refreshClient = { source.snapshot = signedInSnapshot(org: "org_b", name: "B") }
    let switched = await coordinator.recoverChatSession(for: owner, allowRetry: true)
    XCTAssertEqual(switched, .ignore)
    XCTAssertEqual(coordinator.state.identity?.organizationId, "org_b")
    XCTAssertEqual(coordinator.state.destination, .status)
    await coordinator.stop()
  }

  @MainActor
  func testOfflineChatRecoveryKeepsTheAccountAndOffersManualRetry() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    let owner = try XCTUnwrap(coordinator.state.webChatIdentity)
    source.refreshClient = { throw URLError(.notConnectedToInternet) }
    let recovery = await coordinator.recoverChatSession(for: owner, allowRetry: true)
    XCTAssertEqual(recovery, .showFailure)
    XCTAssertTrue(coordinator.state.retryingConnection)
    XCTAssertEqual(coordinator.state.webChatIdentity, owner)
    await coordinator.stop()
  }

  @MainActor
  func testOfflineRefreshRetainsTheWindowOnlyWithinTheVerifiedWorkspace() async {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    XCTAssertEqual(coordinator.state.destination, .chat)
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/feature-switches/enabled" {
        connection.reply(.object([:]), status: 503)
      } else {
        replySessionRequest(connection)
      }
    }
    await coordinator.synchronize()
    XCTAssertEqual(coordinator.state.webChatIdentity?.organizationId, "org_a")
    XCTAssertFalse(coordinator.state.developerToolsAvailable)

    source.change(signedInSnapshot(org: "org_b", name: "Workspace B"))
    await coordinator.synchronize()
    XCTAssertEqual(coordinator.state.destination, .retry)
    SessionURLProtocol.boundary.set(replySessionRequest)
    await coordinator.synchronize()
    XCTAssertEqual(coordinator.state.destination, .status)
    XCTAssertEqual(coordinator.state.identity?.organizationId, "org_b")
    await coordinator.stop()
  }

  @MainActor
  func testProfileUpdateDuringSwitchRefreshKeepsComputersAvailable() async {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let view = SessionView()
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: view.apply)
    await coordinator.start()
    let pending = PendingSessionResponse()
    let requested = expectation(description: "Workspace switches are refreshing")
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/feature-switches/enabled" {
        pending.hold(connection)
        requested.fulfill()
      } else {
        replySessionRequest(connection)
      }
    }
    let refresh = Task { await coordinator.synchronize() }
    await fulfillment(of: [requested], timeout: 1)
    let renamed = expectation(description: "Profile updates while switches are in flight")
    view.conditions = [("renamed", { $0.organizationName == "Renamed" }, renamed)]
    source.change(signedInSnapshot(name: "Renamed"))
    await fulfillment(of: [renamed], timeout: 1)
    XCTAssertTrue(view.state.computersAvailable)
    pending.reply()
    await refresh.value
    XCTAssertTrue(view.state.computersAvailable)
    await coordinator.stop()
  }

  @MainActor
  func testComputersDoesNotCarryOverToAnotherWorkspace() async {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let view = SessionView()
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: view.apply)
    await coordinator.start()
    XCTAssertTrue(view.state.computersAvailable)
    source.change(signedInSnapshot(org: "org_b", name: "Workspace B"))
    await coordinator.synchronize()
    XCTAssertEqual(view.state.identity?.organizationId, "org_b")
    XCTAssertFalse(view.state.computersAvailable)
    XCTAssertTrue(view.state.canAuthenticateHost)
    await coordinator.stop()
  }

  @MainActor
  func testProfileAndTokenEventsKeepVerifiedScopeWithoutRepeatedConfigurationReads() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary(signedInSnapshot(name: nil))
    let view = SessionView()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: { XCTFail("A profile refresh must retain the host") },
      onChange: view.apply)
    await coordinator.start()
    XCTAssertTrue(view.state.signedIn)
    XCTAssertEqual(view.state.organizationName, "Loaded workspace")
    XCTAssertTrue(view.state.developerToolsAvailable)
    XCTAssertTrue(view.state.chromeAvailable)
    let renamed = expectation(description: "SDK profile change is displayed")
    view.conditions = [("renamed", { $0.organizationName == "Renamed workspace" }, renamed)]
    for _ in 0..<100 { source.change(source.snapshot) }
    source.change(signedInSnapshot(name: "Renamed workspace"))
    await fulfillment(of: [renamed], timeout: 1)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 1)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/org"), 1)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/feature-switches/enabled"), 1)
    let currentToken = try await coordinator.token(forceRefresh: false)
    XCTAssertEqual(currentToken, "token-a")
    await coordinator.synchronize()
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 2)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/feature-switches/enabled"), 2)
    XCTAssertTrue(SessionURLProtocol.boundary.captured.allSatisfy { $0.httpMethod == "GET" })
    await coordinator.stop()
  }

  @MainActor
  func testForegroundRequestsShareAnInFlightSynchronization() async throws {
    let claimed = expectation(description: "Identity check reaches the server")
    let pending = PendingSessionResponse()
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/auth/me" {
        pending.hold(connection)
        claimed.fulfill()
      } else {
        replySessionRequest(connection)
      }
    }
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    let start = Task { await coordinator.start() }
    await fulfillment(of: [claimed], timeout: 1)
    let foregroundStarted = expectation(description: "Foreground synchronization joins")
    let wakeStarted = expectation(description: "Wake synchronization joins")
    let foreground = Task {
      foregroundStarted.fulfill()
      await coordinator.synchronize()
    }
    let wake = Task {
      wakeStarted.fulfill()
      await coordinator.synchronize()
    }
    await fulfillment(of: [foregroundStarted, wakeStarted], timeout: 1)
    pending.reply()
    await start.value
    await foreground.value
    await wake.value
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 1)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/feature-switches/enabled"), 1)
    await coordinator.stop()
  }

  @MainActor
  func testIdentityChangeDuringTokenLookupCannotSubmitTheOldScope() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    source.tokenRead = { _ in
      if source.snapshot.identity?.organizationId == "org_a" {
        source.change(signedInSnapshot(org: "org_b", name: "Workspace B"))
        return "token-a"
      }
      return "token-b"
    }
    let view = SessionView()
    let verified = expectation(description: "New workspace is verified")
    view.conditions = [("verified", { $0.identity?.organizationId == "org_b" }, verified)]
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: view.apply)
    await coordinator.start()
    await fulfillment(of: [verified], timeout: 1)
    XCTAssertFalse(view.state.developerToolsAvailable)
    XCTAssertFalse(view.state.computersAvailable)
    XCTAssertFalse(view.state.chromeAvailable)
    XCTAssertTrue(
      SessionURLProtocol.boundary.captured.allSatisfy {
        $0.value(forHTTPHeaderField: "Authorization") == "Bearer token-b"
      })
    let currentToken = try await coordinator.token(forceRefresh: false)
    XCTAssertEqual(currentToken, "token-b")
    await coordinator.stop()
  }

  @MainActor
  func testFailedConfigurationRecoveryRetainsIdentityAndDisablesDeveloperTools() async throws {
    let recovered = expectation(description: "Configuration recovers through bounded retry")
    let count = SessionRequestCount()
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/feature-switches/enabled", count.next() == 1 {
        connection.reply(.object([:]), status: 503)
      } else {
        replySessionRequest(connection)
      }
    }
    let source = SessionBoundary()
    let view = SessionView()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: { XCTFail("A provider failure is not a sign-out") },
      onChange: view.apply)
    await coordinator.start()
    XCTAssertTrue(view.state.signedIn)
    XCTAssertFalse(view.state.developerToolsAvailable)
    XCTAssertFalse(view.state.chromeAvailable)
    XCTAssertFalse(view.state.computersAvailable)
    XCTAssertNotNil(view.state.error)
    XCTAssertEqual(view.state.destination, .retry)
    view.conditions = [
      (
        "recovered",
        { $0.developerToolsAvailable && $0.chromeAvailable && $0.error == nil },
        recovered
      )
    ]
    await fulfillment(of: [recovered], timeout: 4)
    XCTAssertEqual(view.state.destination, .chat)
    XCTAssertTrue(view.state.computersAvailable)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/feature-switches/enabled"), 2)
    await coordinator.stop()
  }

  @MainActor
  func testRestoredSessionWaitsForVerificationAfterTimeoutAndRecoversWithoutSignIn() async throws {
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url?.path == "/api/auth/me",
        SessionURLProtocol.boundary.count("/api/auth/me") == 1
      {
        connection.client?.urlProtocol(connection, didFailWithError: URLError(.timedOut))
      } else {
        replySessionRequest(connection)
      }
    }
    let view = SessionView()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: SessionBoundary(), api: api, stopHost: {}, onChange: { state in
        XCTAssertTrue(state.preparing || state.signedIn, "Do not offer sign-in during recovery")
        view.apply(state)
      })
    await coordinator.start()
    XCTAssertTrue(view.state.preparing)
    XCTAssertTrue(view.state.retryingConnection)
    XCTAssertNotNil(view.state.error)
    XCTAssertFalse(view.state.canAuthenticateHost)
    let recovered = expectation(description: "Retry verifies the restored account")
    view.conditions = [
      ("verified", { $0.signedIn && $0.canAuthenticateHost && !$0.preparing }, recovered)
    ]
    await fulfillment(of: [recovered], timeout: 4)
    XCTAssertFalse(view.state.retryingConnection)
    XCTAssertNil(view.state.error)
    let token = try await coordinator.token(forceRefresh: false)
    XCTAssertEqual(token, "token-a")
    await coordinator.stop()
  }

  @MainActor
  func testIdentityHTMLFailureKeepsTheVerifiedAccountAndRecovers() async throws {
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/auth/me",
        SessionURLProtocol.boundary.count("/api/auth/me") == 2
      {
        connection.replyData(
          Data("<html>Bad Gateway</html>".utf8), status: 502,
          headers: ["Content-Type": "text/html"])
      } else {
        replySessionRequest(connection)
      }
    }
    let source = SessionBoundary()
    let view = SessionView()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: { XCTFail("A gateway failure is not a sign-out") },
      onChange: view.apply)
    await coordinator.start()
    XCTAssertTrue(view.state.signedIn)
    await coordinator.synchronize()
    XCTAssertTrue(view.state.signedIn)
    XCTAssertTrue(view.state.canAuthenticateHost)
    XCTAssertTrue(view.state.retryingConnection)
    XCTAssertFalse(view.state.preparing)
    XCTAssertEqual(view.state.error, String(localized: "We couldn’t verify your account. Try again."))
    let recovered = expectation(description: "The existing retry re-verifies the account")
    view.conditions = [
      ("recovered", { $0.signedIn && $0.developerToolsAvailable && $0.error == nil }, recovered)
    ]
    await fulfillment(of: [recovered], timeout: 4)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 3)
    let token = try await coordinator.token(forceRefresh: false)
    XCTAssertEqual(token, "token-a")
    await coordinator.stop()
  }

  @MainActor
  func testRejectedAuthenticationRefreshesOnceAndCannotKeepAHostGrant() async throws {
    SessionURLProtocol.boundary.set { connection in
      connection.replyData(
        Data("<html>Unauthorized</html>".utf8), status: 401,
        headers: ["Content-Type": "text/html"])
    }
    let source = SessionBoundary()
    var forcedRefreshes = 0
    source.tokenRead = { force in
      if force { forcedRefreshes += 1 }
      return "token-a"
    }
    let view = SessionView()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: view.apply)
    await coordinator.start()
    XCTAssertFalse(view.state.preparing)
    XCTAssertFalse(view.state.retryingConnection)
    XCTAssertEqual(forcedRefreshes, 1)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 2)
    XCTAssertFalse(view.state.signedIn)
    do {
      _ = try await coordinator.token(forceRefresh: false)
      XCTFail("An unverified identity cannot authenticate host requests")
    } catch {
      XCTAssertEqual((error as? DesktopFailure)?.code, "unauthenticated")
    }
    await coordinator.stop()
  }

  @MainActor
  func testRemoteRejectionRefreshesTheSDKAndPublishesSignedOut() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let view = SessionView()
    let retired = expectation(description: "Remote sign-out closes the host")
    let signedOut = expectation(description: "Account UI reflects remote rejection")
    var stopping = false
    view.conditions = [
      ("signedout", { !$0.preparing && !$0.signedIn && stopping }, signedOut)
    ]
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api,
      stopHost: {
        if !stopping {
          stopping = true
          retired.fulfill()
        }
      },
      onChange: view.apply)
    await coordinator.start()
    source.refreshClient = {
      source.change(DesktopSessionSnapshot(loaded: true, active: false, identity: nil))
    }
    coordinator.authorityRejected(.authentication)
    await fulfillment(of: [retired, signedOut], timeout: 1)
    XCTAssertFalse(view.state.developerToolsAvailable)
    XCTAssertFalse(view.state.chromeAvailable)
    await coordinator.stop()
  }

  @MainActor
  func testClerkActivationAndSignOutStartAndRetireHostAccess() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary(signedInSnapshot(active: false))
    let view = SessionView()
    let verified = expectation(description: "Active workspace is verified and configured")
    let retired = expectation(description: "Clerk sign-out stops the host")
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api,
      stopHost: {
        if source.snapshot.identity == nil { retired.fulfill() }
      },
      onChange: view.apply)
    await coordinator.start()
    XCTAssertEqual(view.state.destination, .signIn)
    XCTAssertFalse(view.state.signedIn)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 0)
    view.conditions = [
      ("verified", { $0.canAuthenticateHost && $0.computersAvailable }, verified)
    ]
    source.change(signedInSnapshot())
    await fulfillment(of: [verified], timeout: 1)
    XCTAssertTrue(view.state.signedIn)
    XCTAssertTrue(view.state.chromeAvailable)
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 1)
    source.change(DesktopSessionSnapshot(loaded: true, active: false, identity: nil))
    await fulfillment(of: [retired], timeout: 1)
    XCTAssertEqual(view.state.destination, .signIn)
    XCTAssertFalse(view.state.signedIn)
    XCTAssertFalse(view.state.canAuthenticateHost)
    XCTAssertFalse(view.state.computersAvailable)
    XCTAssertFalse(view.state.chromeAvailable)
    await coordinator.stop()
  }

  @MainActor
  func testRejectedHostRequiresReconnectEvenAfterAccountRefresh() async {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    XCTAssertTrue(coordinator.state.canAuthenticateHost)
    XCTAssertFalse(coordinator.requiresReconnect)
    coordinator.authorityRejected(.connectionInvalid)
    source.change(signedInSnapshot(name: "Renamed workspace"))
    await coordinator.synchronize()
    XCTAssertTrue(coordinator.state.canAuthenticateHost)
    XCTAssertTrue(coordinator.requiresReconnect)
    await coordinator.prepareForReconnect()
    XCTAssertFalse(coordinator.requiresReconnect)
    await coordinator.stop()
  }

  @MainActor
  func testFailedSwitchKeepsTheOldHostStoppedAndTheNewWorkspaceConnectsAutomatically() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    do {
      try await coordinator.transition {
        throw DesktopFailure("network_error", "Workspace activation failed")
      }
      XCTFail("The failed SDK operation must reach the caller")
    } catch {
      XCTAssertEqual((error as? DesktopFailure)?.code, "network_error")
    }
    XCTAssertEqual(coordinator.state.identity?.organizationId, "org_a")
    XCTAssertTrue(coordinator.requiresReconnect)
    try await coordinator.transition { source.change(signedInSnapshot(org: "org_b", name: "Workspace B")) }
    XCTAssertEqual(coordinator.state.identity?.organizationId, "org_b")
    XCTAssertTrue(coordinator.state.canAuthenticateHost)
    XCTAssertFalse(coordinator.requiresReconnect)
    await coordinator.stop()
  }

  @MainActor
  func testMismatchedServerIdentityRetiresThePreviouslyVerifiedGrant() async throws {
    let calls = SessionRequestCount()
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/auth/me", calls.next() > 1 {
        connection.reply(
          .object([
            "userId": .string("user_a"), "sessionId": .string("session_a"),
            "orgId": .string("org_b"), "email": .string("member@example.test"),
          ]))
      } else {
        replySessionRequest(connection)
      }
    }
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    XCTAssertTrue(coordinator.state.signedIn)
    await coordinator.synchronize()
    XCTAssertFalse(coordinator.state.signedIn)
    do {
      _ = try await coordinator.token(forceRefresh: false)
      XCTFail("A mismatched server identity must not retain command authority")
    } catch {
      XCTAssertEqual((error as? DesktopFailure)?.code, "unauthenticated")
    }
    await coordinator.stop()
  }

  @MainActor
  func testForbiddenFeatureSwitchReadKeepsTheAccountAndHostAuthentication() async throws {
    SessionURLProtocol.boundary.set { connection in
      if connection.request.url!.path == "/api/feature-switches/enabled" {
        connection.reply(.object([:]), status: 403)
      } else {
        replySessionRequest(connection)
      }
    }
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api,
      stopHost: { XCTFail("A debug configuration denial is not sign-out") },
      onChange: { _ in })
    await coordinator.start()
    XCTAssertTrue(coordinator.state.signedIn)
    XCTAssertEqual(coordinator.state.destination, .retry)
    XCTAssertTrue(coordinator.state.canAuthenticateHost)
    XCTAssertFalse(coordinator.state.developerToolsAvailable)
    XCTAssertFalse(coordinator.state.chromeAvailable)
    XCTAssertFalse(coordinator.state.computersAvailable)
    let token = try await coordinator.token(forceRefresh: false)
    XCTAssertEqual(token, "token-a")
    await coordinator.stop()
  }

  @MainActor
  func testForbiddenIdentityReadShowsTheSDKAccountWithoutGrantingHostAccess() async throws {
    SessionURLProtocol.boundary.set { connection in
      connection.replyData(
        Data("<html>Forbidden</html>".utf8), status: 403,
        headers: ["Content-Type": "text/html"])
    }
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    XCTAssertTrue(coordinator.state.signedIn)
    XCTAssertFalse(coordinator.state.canAuthenticateHost)
    XCTAssertTrue(coordinator.requiresReconnect)
    do {
      _ = try await coordinator.token(forceRefresh: false)
      XCTFail("The displayed SDK account does not grant host access")
    } catch {
      XCTAssertEqual((error as? DesktopFailure)?.code, "unauthenticated")
    }
    await coordinator.stop()
  }

  @MainActor
  func testShutdownFinishesSDKObservationAndRetiresTheTokenProvider() async throws {
    SessionURLProtocol.boundary.set(replySessionRequest)
    let source = SessionBoundary()
    let (api, session) = sessionTestAPI()
    defer { session.invalidateAndCancel() }
    let coordinator = DesktopSessionCoordinator(
      source: source, api: api, stopHost: {}, onChange: { _ in })
    await coordinator.start()
    await coordinator.stop()
    source.change(signedInSnapshot(org: "org_b", name: "Workspace B"))
    await coordinator.synchronize()
    XCTAssertEqual(SessionURLProtocol.boundary.count("/api/auth/me"), 1)
    do {
      _ = try await coordinator.token(forceRefresh: false)
      XCTFail("A retired callback cannot obtain authentication")
    } catch {
      XCTAssertEqual((error as? DesktopFailure)?.code, "unauthenticated")
    }
  }
}

private final class PendingSessionResponse: @unchecked Sendable {
  private let lock = NSLock()
  private var connection: SessionURLProtocol?
  func hold(_ connection: SessionURLProtocol) { lock.withLock { self.connection = connection } }
  func reply() { replySessionRequest(lock.withLock { connection }!) }
}

private final class SessionRequestCount: @unchecked Sendable {
  private let lock = NSLock()
  private var value = 0
  func next() -> Int {
    lock.withLock {
      value += 1
      return value
    }
  }
  var current: Int { lock.withLock { value } }
}

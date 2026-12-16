import Foundation
import XCTest

@testable import OkouCore

private func registeredHostResponse(generation: Int = 1, presence: Bool = false) -> JSONValue {
  var response = JSONValue.object([
    "hostId": .string("00000000-0000-0000-0000-000000000001"),
    "connectionGeneration": .number(Double(generation)),
    "commandNotifications": .object([
      "channelName": .string(
        "computer-use-host:user_test:org_test:00000000-0000-0000-0000-000000000001:\(generation)"),
      "eventName": .string("commandsChanged"),
    ]),
  ])
  if presence { response["livenessMode"] = .string("presence") }
  return response
}

private actor NotificationBoundary: CommandNotifications {
  private let attachedOnStart: Bool
  private let onStart: @Sendable () -> Void
  private var continuation: AsyncStream<CommandNotificationEvent>.Continuation?
  private var tokenProvider: (@Sendable () async throws -> JSONValue)?

  init(attachedOnStart: Bool = true, onStart: @escaping @Sendable () -> Void = {}) {
    self.attachedOnStart = attachedOnStart
    self.onStart = onStart
  }

  func start(
    subscription: CommandNotificationSubscription,
    tokenProvider: @escaping @Sendable () async throws -> JSONValue
  ) async throws -> AsyncStream<CommandNotificationEvent> {
    try Task.checkCancellation()
    let stream = AsyncStream<CommandNotificationEvent>.makeStream()
    continuation = stream.continuation
    self.tokenProvider = tokenProvider
    onStart()
    if attachedOnStart { continuation?.yield(.ready) }
    return stream.stream
  }
  func requestUpdate() { continuation?.yield(.updateRequested) }
  func accessChanged() { continuation?.yield(.accessChanged) }
  func agentAccessRevoked() { continuation?.yield(.agentAccessRevoked) }
  func accessRevoked() { continuation?.yield(.accessRevoked) }
  func pipeWake(_ payload: JSONValue) { continuation?.yield(.pipeWake(payload)) }
  func unavailable() { continuation?.yield(.unavailable("Notification connection unavailable", code: 80003)) }
  func reconnect() { continuation?.yield(.ready) }
  func renew() async throws -> JSONValue {
    guard let tokenProvider else { throw CancellationError() }
    return try await tokenProvider()
  }
  func tokenCallback() -> (@Sendable () async throws -> JSONValue)? { tokenProvider }
  func stop() {
    continuation?.finish()
    continuation = nil
    tokenProvider = nil
  }
}

private final class RequestCount: @unchecked Sendable {
  private let lock = NSLock()
  private var count = 0
  func next() -> Int {
    lock.withLock {
      count += 1
      return count
    }
  }
  var value: Int { lock.withLock { count } }
}

private func heartbeatResponse(pending: Bool) -> JSONValue {
  .object([
    "ok": .bool(true), "hostId": .string("00000000-0000-0000-0000-000000000001"),
    "hasPendingCommands": .bool(pending),
  ])
}

private func upgradeRequiredResponse(minimum: String) -> JSONValue {
  .object([
    "error": .object([
      "code": .string("DESKTOP_UPDATE_REQUIRED"), "message": .string("Update Okou to continue."),
    ]),
    "minimumSupportedVersion": .string(minimum),
  ])
}

private func notificationTestSession() -> URLSession {
  let configuration = URLSessionConfiguration.ephemeral
  configuration.protocolClasses = [URLProtocolFixture.self]
  return URLSession(configuration: configuration)
}

private func notificationTestRuntime(
  session: URLSession, notifications: NotificationBoundary,
  enableRemoteAccessSync: Bool = false,
  requestUpdate: (@MainActor @Sendable () -> Void)? = nil,
  now: @escaping @Sendable () -> ContinuousClock.Instant = { .now },
  awakeNow: @escaping @Sendable () -> SuspendingClock.Instant = { .now },
  tokenProvider: @escaping @Sendable (Bool) async throws -> String = { _ in "clerk-session" },
  onChange: @escaping @MainActor @Sendable (RuntimeState) -> Void = { _ in }
) -> HostRuntime {
  HostRuntime(
    api: APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.52.0", session: session,
      now: now, awakeNow: awakeNow),
    executor: CommandExecutor(),
    installationId: UUID().uuidString, hostName: "Test Mac", version: "0.52.0",
    notifications: notifications, enableRemoteAccessSync: enableRemoteAccessSync,
    requestUpdate: requestUpdate, tokenProvider: tokenProvider, onChange: onChange)
}

/// Keeps the host lifecycle and `NodeProcessManager` real; only the node child
/// process (`NodeLaunchRecorder`) and HTTP are replaced.
private func nodeTestRuntime(
  session: URLSession, notifications: NotificationBoundary, recorder: NodeLaunchRecorder,
  onChange: @escaping @MainActor @Sendable (RuntimeState) -> Void = { _ in }
) -> HostRuntime {
  let node = NodeProcessManager(
    launcher: { onOutputLine, onExit in
      recorder.launch(onOutputLine: onOutputLine, onExit: onExit)
    },
    restartPolicy: NodeRestartPolicy(
      initialDelay: .milliseconds(10), maximumDelay: .milliseconds(40), stableUptime: .seconds(60)))
  return HostRuntime(
    api: APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.56.0", session: session),
    executor: CommandExecutor(node: node),
    installationId: UUID().uuidString, hostName: "Test Mac", version: "0.56.0",
    notifications: notifications, tokenProvider: { _ in "clerk-session" }, onChange: onChange)
}

/// Node stdin writes have no completion signal, so poll the fake node's input.
private func waitForNode(
  _ description: String, timeout: Duration = .seconds(3), _ condition: () -> Bool
) async {
  var waited: Duration = .zero
  while !condition() {
    guard waited < timeout else {
      XCTFail("Timed out waiting for \(description)")
      return
    }
    try? await Task.sleep(for: .milliseconds(10))
    waited += .milliseconds(10)
  }
}

private final class RecordedBody: @unchecked Sendable {
  private let lock = NSLock()
  private var body: JSONValue?
  func record(_ value: JSONValue) { lock.withLock { body = value } }
  var value: JSONValue? { lock.withLock { body } }
}

private final class HTTPBoundary: @unchecked Sendable {
  private let lock = NSLock()
  private var handler: (@Sendable (URLProtocolFixture) -> Void)?
  func set(_ handler: @escaping @Sendable (URLProtocolFixture) -> Void) {
    lock.withLock { self.handler = handler }
  }
  func serve(_ connection: URLProtocolFixture) { lock.withLock { handler }?(connection) }
}

private final class URLProtocolFixture: URLProtocol, @unchecked Sendable {
  static let boundary = HTTPBoundary()
  private let stopLock = NSLock()
  private var onStop: (@Sendable () -> Void)?
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func startLoading() { Self.boundary.serve(self) }
  override func stopLoading() {
    let handler = stopLock.withLock {
      defer { onStop = nil }
      return onStop
    }
    handler?()
  }
  func whenStopped(_ handler: @escaping @Sendable () -> Void) {
    stopLock.withLock { onStop = handler }
  }
  func reply(_ body: JSONValue, status: Int = 200, headers: [String: String] = [:]) {
    replyData(try! JSONEncoder().encode(body), status: status, headers: headers)
  }
  func replyData(_ data: Data, status: Int, headers: [String: String] = [:]) {
    let response = HTTPURLResponse(
      url: request.url!, statusCode: status, httpVersion: "HTTP/1.1",
      headerFields: ["Content-Type": "application/json"].merging(headers) { _, value in value })!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: data)
    client?.urlProtocolDidFinishLoading(self)
  }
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
}

private final class PendingResponse: @unchecked Sendable {
  private let lock = NSLock()
  private var connection: URLProtocolFixture?
  func hold(_ value: URLProtocolFixture) { lock.withLock { connection = value } }
  func reply(_ value: JSONValue, status: Int = 200) {
    guard let connection = lock.withLock({ self.connection }) else {
      XCTFail("Cannot reply before a pending HTTP request arrives")
      return
    }
    connection.reply(value, status: status)
  }
}

private final class CompletionFlag: @unchecked Sendable {
  private let lock = NSLock()
  private var completed = false
  func finish() { lock.withLock { completed = true } }
  var value: Bool { lock.withLock { completed } }
}

private final class StateTransitions: @unchecked Sendable {
  private let lock = NSLock()
  private var seen: Set<String> = []
  func notify(_ key: String, expectation: XCTestExpectation) {
    if lock.withLock({ seen.insert(key).inserted }) { expectation.fulfill() }
  }
  func hasSeen(_ key: String) -> Bool { lock.withLock { seen.contains(key) } }
}

final class HostLifecycleTests: XCTestCase, @unchecked Sendable {
  @MainActor
  func testHeartbeatRetainsHTTPHeadersWhenItsResponseBodyDisconnects() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let server = try HeartbeatFaultServer()
    addTeardownBlock { server.close() }
    let recovering = expectation(description: "A partial response enters recovery")
    let recovered = expectation(description: "The next heartbeat recovers the same host")
    let transitions = StateTransitions()
    let session = URLSession(configuration: .ephemeral)
    defer { session.invalidateAndCancel() }
    let runtime = HostRuntime(
      api: APIClient(baseURL: server.baseURL, version: "0.54.11", session: session),
      executor: CommandExecutor(),
      installationId: UUID().uuidString, hostName: "Test Mac", version: "0.54.11",
      notifications: NotificationBoundary(attachedOnStart: false),
      tokenProvider: { _ in "private-cached-token" },
      onChange: { state in
        if state.status == "recovering" {
          transitions.notify("recovering", expectation: recovering)
        } else if state.status == "online" && transitions.hasSeen("recovering") {
          transitions.notify("recovered", expectation: recovered)
        }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [recovering, recovered], timeout: 8, enforceOrder: true)
    await runtime.stop()
    let events = try collector.events()
    let failed = try XCTUnwrap(events.first { $0["tags"]["heartbeatOutcome"].string == "failed" })
    let restored = try XCTUnwrap(
      events.first { $0["tags"]["heartbeatOutcome"].string == "recovered" })
    let failure = failed["contexts"]["heartbeat"]["firstFailure"]
    let request = try XCTUnwrap(failure["requests"].array?.first)
    XCTAssertEqual(request["urlErrorCode"].number, -1005)
    XCTAssertEqual(request["status"].number, 200)
    XCTAssertEqual(request["responseHeaders"]["cf-ray"].string, "partial-response-ray")
    let transaction = try XCTUnwrap(request["transport"]["transactions"].array?.last)
    XCTAssertEqual(transaction["responseStarted"].bool, true)
    XCTAssertEqual(transaction["status"].number, 200)
    XCTAssertEqual(failure["operation"]["phase"].string, "http_request")
    XCTAssertEqual(
      failed["contexts"]["heartbeat"]["episodeId"], restored["contexts"]["heartbeat"]["episodeId"])
    for event in events {
      XCTAssertFalse(event.formatted.contains("private-response-body"))
      XCTAssertFalse(event.formatted.contains("private-response-cookie"))
      XCTAssertFalse(event.formatted.contains("private-cached-token"))
      XCTAssertFalse(event.formatted.contains(server.baseURL.absoluteString))
    }
  }

  @MainActor
  func testHeartbeatTokenFailureIdentifiesItsPhaseAndRecovers() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let recovering = expectation(description: "A token error enters recovery")
    let recovered = expectation(description: "A successful token read restores the host")
    let transitions = StateTransitions()
    let tokens = RequestCount()
    let started = ContinuousClock.now
    let awakeStarted = SuspendingClock.now
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      if connection.request.url!.path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if connection.request.url!.path.hasSuffix("/heartbeat") {
        connection.reply(heartbeatResponse(pending: false))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: NotificationBoundary(attachedOnStart: false),
      now: { started.advanced(by: .seconds(tokens.value >= 2 ? 31 : 0)) },
      awakeNow: { awakeStarted.advanced(by: .seconds(tokens.value >= 2 ? 1 : 0)) },
      tokenProvider: { _ in
        if tokens.next() == 2 {
          throw URLError(
            .secureConnectionFailed, userInfo: [NSLocalizedDescriptionKey: "private-token-error"])
        }
        return "private-cached-token"
      },
      onChange: { state in
        if state.status == "recovering" {
          transitions.notify("recovering", expectation: recovering)
        } else if state.status == "online" && transitions.hasSeen("recovering") {
          transitions.notify("recovered", expectation: recovered)
        }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [recovering, recovered], timeout: 8, enforceOrder: true)
    await runtime.stop()
    let events = try collector.events()
    let failed = try XCTUnwrap(events.first { $0["tags"]["heartbeatOutcome"].string == "failed" })
    let failure = failed["contexts"]["heartbeat"]["firstFailure"]
    XCTAssertEqual(events.compactMap { $0["level"].string }, ["info", "info"])
    XCTAssertEqual(failure["requests"].array?.count, 0)
    XCTAssertEqual(failure["operation"]["phase"].string, "token_lookup")
    let operation = failure["operation"]
    XCTAssertEqual(operation["durationMs"].number, 31_000)
    XCTAssertEqual(operation["awakeElapsedMs"].number, 1_000)
    XCTAssertEqual(operation["systemSuspendedMs"].number, 30_000)
    let authentication = try XCTUnwrap(operation["phaseTimings"].array?.first)
    XCTAssertEqual(authentication["urlErrorCode"].number, -1200)
    XCTAssertEqual(authentication["outcome"].string, "failed")
    XCTAssertEqual(authentication["durationMs"].number, 31_000)
    XCTAssertEqual(authentication["awakeElapsedMs"].number, 1_000)
    XCTAssertEqual(authentication["systemSuspendedMs"].number, 30_000)
    for event in events {
      XCTAssertFalse(event.formatted.contains("private-token-error"))
      XCTAssertFalse(event.formatted.contains("private-cached-token"))
    }
  }

  @MainActor
  func testHeartbeatFailureAndRecoveryDeliverCorrelatedSafeSentryDiagnostics() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let recovering = expectation(description: "HTML heartbeat failure enters recovery")
    let recovered = expectation(description: "A later heartbeat restores the host")
    let transitions = StateTransitions()
    let beats = RequestCount()
    let started = ContinuousClock.now
    let awakeStarted = SuspendingClock.now
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/heartbeat") {
        XCTAssertNotNil(connection.request.value(forHTTPHeaderField: "x-client-request-id"))
        XCTAssertNotNil(connection.request.value(forHTTPHeaderField: "x-client-session-id"))
        switch beats.next() {
        case 1:
          connection.reply(.object([:]), status: 401)
        case 2:
          connection.replyData(
            Data("<html>private-response-body</html>".utf8), status: 502,
            headers: [
              "Content-Type": "text/html", "CF-Ray": "test-first-ray-LAX",
              "X-Vercel-ID": String(repeating: "v", count: 300),
              "Set-Cookie": "private-response-cookie",
            ])
        case 3:
          connection.reply(
            .object(["error": .string("private-response-body")]), status: 503,
            headers: ["CF-Ray": "test-second-ray-LAX", "X-Vercel-ID": "test-vercel-id"])
        default:
          connection.reply(heartbeatResponse(pending: false), headers: ["CF-Ray": "recovered-ray"])
        }
      } else if path.hasSuffix("/next") {
        connection.reply(.object(["status": .string("idle")]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: NotificationBoundary(),
      now: { started.advanced(by: .seconds(beats.value >= 2 ? 31 : 0)) },
      awakeNow: { awakeStarted.advanced(by: .seconds(beats.value >= 2 ? 1 : 0)) },
      tokenProvider: { force in force ? "private-refreshed-token" : "private-cached-token" },
      onChange: { state in
        if state.status == "recovering" {
          transitions.notify("recovering", expectation: recovering)
        } else if state.status == "online" && transitions.hasSeen("recovering") {
          transitions.notify("recovered", expectation: recovered)
        }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [recovering, recovered], timeout: 12, enforceOrder: true)
    await runtime.stop()

    let events = try collector.events()
    XCTAssertEqual(events.count, 2)
    XCTAssertEqual(events.compactMap { $0["level"].string }, ["info", "info"])
    let failed = try XCTUnwrap(events.first { $0["tags"]["heartbeatOutcome"].string == "failed" })
    let restored = try XCTUnwrap(
      events.first { $0["tags"]["heartbeatOutcome"].string == "recovered" })
    let first = failed["contexts"]["heartbeat"]
    let summary = restored["contexts"]["heartbeat"]
    XCTAssertEqual(first["episodeId"], summary["episodeId"])
    XCTAssertEqual(failed["tags"]["heartbeatEpisodeId"], first["episodeId"])
    XCTAssertEqual(restored["tags"]["heartbeatEpisodeId"], first["episodeId"])
    XCTAssertNotNil(first["episodeId"].string.flatMap(UUID.init(uuidString:)))
    XCTAssertEqual(summary["failedAttempts"].number, 2)
    XCTAssertEqual(summary["pathTemplate"].string, "/api/computer-use/hosts/:hostId/heartbeat")
    let requests = try XCTUnwrap(first["firstFailure"]["requests"].array)
    XCTAssertEqual(first["firstFailure"]["errorType"].string, "DesktopFailure")
    XCTAssertEqual(
      first["firstFailure"]["operation"]["phaseTimings"].array?.compactMap { $0["phase"].string },
      ["token_lookup", "token_refresh"])
    XCTAssertEqual(requests.compactMap { $0["status"].number }, [401, 502])
    XCTAssertNotEqual(requests[0]["clientRequestId"], requests[1]["clientRequestId"])
    XCTAssertEqual(requests[0]["clientSessionId"], requests[1]["clientSessionId"])
    XCTAssertEqual(requests[1]["responseHeaders"]["cf-ray"].string, "test-first-ray-LAX")
    XCTAssertEqual(requests[1]["responseHeaders"]["content-type"].string, "text/html")
    XCTAssertEqual(requests[1]["responseHeaders"]["x-vercel-id"].string?.count, 256)
    XCTAssertEqual(requests[1]["durationMs"].number, 31_000)
    XCTAssertEqual(requests[1]["awakeElapsedMs"].number, 1_000)
    XCTAssertEqual(requests[1]["systemSuspendedMs"].number, 30_000)
    let operation = first["firstFailure"]["operation"]
    XCTAssertEqual(operation["durationMs"].number, 31_000)
    XCTAssertEqual(operation["awakeElapsedMs"].number, 1_000)
    XCTAssertEqual(operation["systemSuspendedMs"].number, 30_000)
    let retries = try XCTUnwrap(summary["recentFailures"].array)
    XCTAssertEqual(retries.count, 2)
    XCTAssertEqual(retries[1]["requests"].array?.last?["status"].number, 503)
    XCTAssertEqual(summary["finalRequests"].array?.last?["status"].number, 200)
    XCTAssertEqual(summary["finalOperation"]["durationMs"].number, 0)
    XCTAssertEqual(summary["finalOperation"]["awakeElapsedMs"].number, 0)
    XCTAssertEqual(summary["finalOperation"]["systemSuspendedMs"].number, 0)
    XCTAssertEqual(
      summary["finalRequests"].array?.last?["clientSessionId"], requests[1]["clientSessionId"])
    for event in events {
      XCTAssertFalse(event.formatted.contains("private-response-body"))
      XCTAssertFalse(event.formatted.contains("private-response-cookie"))
      XCTAssertFalse(event.formatted.contains("private-cached-token"))
      XCTAssertFalse(event.formatted.contains("private-refreshed-token"))
      XCTAssertFalse(event.formatted.contains("00000000-0000-0000-0000-000000000001"))
    }
  }

  @MainActor
  func testStoppingAfterHeartbeatTransportFailureClosesItsSentryEpisode() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let recovering = expectation(description: "Transport failure enters recovery")
    let transitions = StateTransitions()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/heartbeat") {
        connection.client?.urlProtocol(
          connection,
          didFailWithError: URLError(
            .cannotFindHost, userInfo: [NSLocalizedDescriptionKey: "private-transport-description"])
        )
      } else if path.hasSuffix("/next") {
        connection.reply(.object(["status": .string("idle")]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: NotificationBoundary(),
      onChange: { state in
        if state.status == "recovering" {
          transitions.notify("recovering", expectation: recovering)
        }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [recovering], timeout: 4)
    await runtime.stop()
    let events = try collector.events()
    XCTAssertEqual(events.count, 2)
    let failed = try XCTUnwrap(events.first { $0["tags"]["heartbeatOutcome"].string == "failed" })
    let stopped = try XCTUnwrap(events.first { $0["tags"]["heartbeatOutcome"].string == "stopped" })
    XCTAssertEqual(
      failed["contexts"]["heartbeat"]["episodeId"], stopped["contexts"]["heartbeat"]["episodeId"])
    let request = try XCTUnwrap(
      failed["contexts"]["heartbeat"]["firstFailure"]["requests"].array?.first)
    XCTAssertEqual(request["urlErrorCode"].number, Double(URLError.cannotFindHost.rawValue))
    XCTAssertNotNil(request["clientRequestId"].string)
    XCTAssertFalse(stopped.formatted.contains("private-transport-description"))
  }

  @MainActor
  func testHealthyHeartbeatAndStopDoNotUploadSentryEvents() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let heartbeat = expectation(description: "Healthy heartbeat reaches the online state")
    let beats = RequestCount()
    let transitions = StateTransitions()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/heartbeat") {
        _ = beats.next()
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/next") {
        connection.reply(.object(["status": .string("idle")]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: NotificationBoundary(),
      onChange: { state in
        if state.status == "online" && beats.value > 0 {
          transitions.notify("heartbeat", expectation: heartbeat)
        }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [heartbeat], timeout: 4)
    await runtime.stop()
    XCTAssertEqual(try collector.events().count, 0)
  }

  func testRealtimeRenewalUsesTheSharedEndpointAndCurrentSessionToken() async throws {
    let started = expectation(description: "Notification adapter is ready")
    let rotated = CompletionFlag()
    let requests = RequestCount()
    let notifications = NotificationBoundary(attachedOnStart: false, onStart: { started.fulfill() })
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path == "/api/realtime/token" {
        XCTAssertEqual(connection.request.httpMethod, "GET")
        XCTAssertEqual(connection.body, .null)
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"),
          rotated.value ? "Bearer renewed-session" : "Bearer first-session")
        connection.reply(.object(["token": .string("jwt-\(requests.next())")]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: notifications,
      tokenProvider: { _ in rotated.value ? "renewed-session" : "first-session" })
    await runtime.start()
    await fulfillment(of: [started], timeout: 1)
    let first = try await notifications.renew()
    XCTAssertEqual(first["token"].string, "jwt-1")
    rotated.finish()
    let second = try await notifications.renew()
    XCTAssertEqual(second["token"].string, "jwt-2")
    await runtime.stop()
    XCTAssertEqual(requests.value, 2)
  }

  func testRetiredNotificationCallbackCannotMintTokensForAReplacementConnection() async throws {
    let firstStarted = expectation(description: "First notification source is ready")
    let replacementStarted = expectation(description: "Replacement notification source is ready")
    let starts = RequestCount()
    let registrations = RequestCount()
    let tokenRequests = RequestCount()
    let notifications = NotificationBoundary(
      attachedOnStart: false,
      onStart: {
        if starts.next() == 1 { firstStarted.fulfill() } else { replacementStarted.fulfill() }
      })
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(generation: registrations.next()))
      } else if path == "/api/realtime/token" {
        XCTAssertEqual(connection.request.httpMethod, "GET")
        connection.reply(.object(["token": .string("jwt-\(tokenRequests.next())")]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications)
    await runtime.start()
    await fulfillment(of: [firstStarted], timeout: 1)
    // Capture what a late SDK auth callback owns before retiring this connection.
    guard let retired = await notifications.tokenCallback() else {
      XCTFail("Notification source must own its token callback")
      await runtime.stop()
      return
    }
    await runtime.stop()
    await runtime.start()
    await fulfillment(of: [replacementStarted], timeout: 1)
    do {
      _ = try await retired()
      XCTFail("A retired callback must not obtain credentials")
    } catch is CancellationError {
    } catch {
      XCTFail("Expected lifecycle cancellation, received \(error)")
    }
    XCTAssertEqual(tokenRequests.value, 0)
    _ = try await notifications.renew()
    XCTAssertEqual(tokenRequests.value, 1)
    await runtime.stop()
  }

  func testStopWaitsForDelayedRegistrationAndStopsItsConnection() async throws {
    let received = expectation(description: "Server received registration")
    let stopping = expectation(description: "Admission is closed")
    let retired = expectation(description: "Late registration connection is stopped")
    let returned = expectation(description: "Stop returned after cleanup")
    let pending = PendingResponse()
    let finished = CompletionFlag()
    let transitions = StateTransitions()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/hosts/register") {
        pending.hold(connection)
        received.fulfill()
      } else if path.hasSuffix("/stop") {
        XCTAssertFalse(finished.value)
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer clerk-session")
        retired.fulfill()
        connection.reply(.object([:]))
      } else {
        XCTFail("A stopped registration must not begin polling or heartbeats: \(path)")
        connection.reply(.object([:]))
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.72", session: session),
      executor: CommandExecutor(),
      installationId: UUID().uuidString, hostName: "Test Mac", version: "0.49.72",
      notifications: NotificationBoundary(),
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        if state.status == "stopping" { transitions.notify("stopping", expectation: stopping) }
      })
    let starting = Task { await runtime.start() }
    await fulfillment(of: [received], timeout: 3)
    let drain = Task {
      await runtime.stop()
      finished.finish()
      returned.fulfill()
    }
    await fulfillment(of: [stopping], timeout: 3)
    // Keep the server response pending long enough to observe an early return.
    try await Task.sleep(for: .milliseconds(100))
    XCTAssertFalse(finished.value)
    pending.reply(
      registeredHostResponse())
    await fulfillment(of: [retired, returned], timeout: 3, enforceOrder: true)
    await starting.value
    await drain.value
  }

  func testUpgradeRejectionClosesAdmissionAndKeepsStopAuthenticated() async throws {
    let rejected = expectation(description: "Upgrade state is published")
    let stopped = expectation(description: "Rejected generation is stopped with its session")
    let transitions = StateTransitions()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      XCTAssertEqual(
        connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer clerk-session")
      if path.hasSuffix("/hosts/register") {
        connection.reply(
          registeredHostResponse(presence: true))
      } else if path.hasSuffix("/state") {
        connection.reply(upgradeRequiredResponse(minimum: "1.6.0"), status: 426)
      } else if path.hasSuffix("/connection-events") {
        connection.reply(.object([:]))
      } else if path.hasSuffix("/stop") {
        stopped.fulfill()
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected host request: \(path)")
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.50.1", session: session),
      executor: CommandExecutor(),
      installationId: UUID().uuidString, hostName: "Test Mac", version: "0.50.1",
      notifications: NotificationBoundary(),
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        if state.updateRequired {
          XCTAssertEqual(state.minimumSupportedVersion, "1.6.0")
          transitions.notify("rejected", expectation: rejected)
        }
      })
    await runtime.start()
    await fulfillment(of: [rejected], timeout: 3)
    await runtime.stop()
    await fulfillment(of: [stopped], timeout: 3)
  }

  func testAPIBoundsAnUnfinishedClaimRequest() async {
    // The budget may expire before URLSession reaches the fixture.
    URLProtocolFixture.boundary.set { _ in }
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session)
    let started = ContinuousClock.now
    do {
      _ = try await api.request(
        ApiRoutes.computerUseHostCommandNext(hostId: "host"), token: "host-token",
        body: .object([:]), timeout: 0.15)
      XCTFail("An unfinished claim must reach its total request deadline")
    } catch let error as DesktopFailure {
      XCTAssertEqual(error.code, "network_error")
      XCTAssertTrue(error.message.contains("timed out"))
    } catch let error as URLError {
      XCTAssertEqual(error.code, .timedOut)
    } catch {
      XCTFail("Expected a request timeout, received \(error)")
    }
    XCTAssertLessThan(started.duration(to: .now).seconds, 2)
  }

  func testAPIPreservesANativeClaimTimeout() async {
    await assertNativeTimeoutAtDeadline(authenticated: false, expired: false)
  }

  func testAPIDeadlineExplainsANativeClaimTimeout() async {
    await assertNativeTimeoutAtDeadline(authenticated: false, expired: true)
  }

  func testAuthenticationPreservesANativeTimeoutAfterRefresh() async {
    await assertNativeTimeoutAtDeadline(authenticated: true, expired: false)
  }

  func testAuthenticationDeadlineExplainsANativeTimeoutAfterRefresh() async {
    await assertNativeTimeoutAtDeadline(authenticated: true, expired: true)
  }

  private func assertNativeTimeoutAtDeadline(authenticated: Bool, expired: Bool) async {
    let started = ContinuousClock.now
    let timedOut = CompletionFlag()
    let requests = RequestCount()
    let tokens = RequestCount()
    URLProtocolFixture.boundary.set { connection in
      let attempt = requests.next()
      if authenticated {
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"),
          attempt == 1 ? "Bearer cached-session" : "Bearer fresh-session")
        if attempt == 1 {
          connection.reply(.object([:]), status: 401)
          return
        }
      }
      // Model an elapsed budget before its sleeper resumes, without delaying HTTP.
      timedOut.finish()
      connection.client?.urlProtocol(connection, didFailWithError: URLError(.timedOut))
    }
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session,
      now: { started.advanced(by: .seconds(expired && timedOut.value ? 30 : 0)) })
    let trace = APIRequestTrace()
    let route = ApiRoutes.computerUseHostCommandNext(hostId: "host")
    do {
      if authenticated {
        _ = try await api.authenticatedRequest(
          route, body: .object([:]), timeout: 30, trace: trace,
          tokenProvider: { force in
            XCTAssertEqual(force, tokens.next() == 2)
            return force ? "fresh-session" : "cached-session"
          })
      } else {
        _ = try await api.request(
          route, token: "host-token", body: .object([:]), trace: trace)
      }
      XCTFail("A native timeout must fail the claim")
    } catch let error as DesktopFailure {
      XCTAssertTrue(expired, "An early native timeout must retain its original error")
      XCTAssertEqual(error.code, "network_error")
      XCTAssertEqual(
        error.message,
        "Desktop API request timed out (POST /api/computer-use/hosts/host/commands/next)")
    } catch let error as URLError {
      XCTAssertFalse(expired, "An exhausted total budget must explain the native timeout")
      XCTAssertEqual(error.code, .timedOut)
    } catch {
      XCTFail("Expected the owning deadline or native timeout, received \(error)")
    }
    let operation = await trace.snapshot()
    XCTAssertEqual(operation.phase, .httpRequest)
    XCTAssertEqual(
      operation.deadline, expired ? (authenticated ? .authenticatedRequest : .httpRequest) : nil)
    XCTAssertEqual(requests.value, authenticated ? 2 : 1)
    XCTAssertEqual(tokens.value, authenticated ? 2 : 0)
    XCTAssertEqual(operation.requests.count, authenticated ? 2 : 1)
    XCTAssertEqual(operation.requests.last?.urlErrorCode, URLError.timedOut.rawValue)
    XCTAssertEqual(
      operation.authentication.map(\.phase), authenticated ? [.tokenLookup, .tokenRefresh] : [])
    if authenticated { XCTAssertEqual(operation.requests.first?.status, 401) }
  }

  func testAPIExpiresAnExhaustedClaimBudget() async {
    URLProtocolFixture.boundary.set { _ in }
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    // Keep a finite transport guard if the explicit deadline regresses.
    configuration.timeoutIntervalForResource = 1
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session)
    let trace = APIRequestTrace()
    do {
      _ = try await api.request(
        ApiRoutes.computerUseHostCommandNext(hostId: "host"), token: "host-token",
        body: .object([:]), timeout: 0, trace: trace)
      XCTFail("An exhausted budget must fail without waiting for transport")
    } catch let error as DesktopFailure {
      XCTAssertEqual(error.code, "network_error")
      XCTAssertTrue(error.message.contains("timed out"))
    } catch {
      XCTFail("Expected the total request deadline, received \(error)")
    }
    let operation = await trace.snapshot()
    XCTAssertEqual(operation.deadline, .httpRequest)
  }

  func testAPICancelsAnUnfinishedClaimRequest() async {
    for authenticated in [false, true] {
      let began = expectation(description: "Server received a claim")
      let stopped = expectation(description: "The pending claim transport was cancelled")
      URLProtocolFixture.boundary.set { connection in
        connection.whenStopped { stopped.fulfill() }
        began.fulfill()
      }
      let session = notificationTestSession()
      defer { session.invalidateAndCancel() }
      let api = APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session)
      let trace = APIRequestTrace()
      let request = Task {
        let route = ApiRoutes.computerUseHostCommandNext(hostId: "host")
        if authenticated {
          return try await api.authenticatedRequest(
            route, body: .object([:]), timeout: 30, trace: trace,
            tokenProvider: { _ in "session" })
        }
        return try await api.request(
          route, token: "host-token", body: .object([:]), trace: trace)
      }
      await fulfillment(of: [began], timeout: 1)
      request.cancel()
      switch await request.result {
      case .success:
        XCTFail("Cancelling an unfinished claim must fail the request")
      case .failure(let error):
        XCTAssertTrue(
          error is CancellationError || (error as? URLError)?.code == .cancelled,
          "Expected cancellation, received \(error)")
      }
      await fulfillment(of: [stopped], timeout: 1)
      let operation = await trace.snapshot()
      XCTAssertNil(operation.deadline, "Caller cancellation must not invent a local deadline")
    }
  }

  func testAPIPreservesNonJSONErrorStatusAndResponseMetadata() async throws {
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.55.0", session: session)
    for status in [401, 403, 409, 426, 502, 503] {
      let data = Data((status == 503 ? "{\"error\":" : "<html>Upstream error</html>").utf8)
      URLProtocolFixture.boundary.set { connection in
        connection.replyData(
          data, status: status,
          headers: [
            "Content-Type": status == 503 ? "application/json" : "text/html", "Retry-After": "3",
          ])
      }
      let response = try await api.request(ApiRoutes.authMe, token: "session")
      XCTAssertEqual(response.status, status)
      XCTAssertEqual(response.body, .null)
      XCTAssertEqual(response.data, data)
      XCTAssertEqual(response.retryAfter, 3)
    }
  }

  func testAPIPreservesStructuredJSONErrorBodies() async throws {
    let body: JSONValue = .object([
      "error": .object(["code": .string("provider_unavailable"), "message": .string("Try later")]),
    ])
    URLProtocolFixture.boundary.set { connection in
      connection.reply(body, status: 503)
    }
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.55.0", session: session)
    let response = try await api.request(ApiRoutes.authMe, token: "session")
    XCTAssertEqual(response.status, 503)
    XCTAssertEqual(response.body, body)
    XCTAssertEqual(try JSONDecoder().decode(JSONValue.self, from: response.data), body)
  }

  func testAPIMalformedSuccessStillFailsJSONDecoding() async throws {
    URLProtocolFixture.boundary.set { connection in
      connection.replyData(
        Data("<html>Invalid success response</html>".utf8), status: 200,
        headers: ["Content-Type": "text/html"])
    }
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.55.0", session: session)
    do {
      _ = try await api.request(ApiRoutes.authMe, token: "session")
      XCTFail("A successful response must retain strict JSON validation")
    } catch is DecodingError {
    }
  }

  func testAuthenticationRefreshesRejectedTokenBeforeReportingTheSameResult() async throws {
    let old = expectation(description: "Cached token rejected")
    let renewed = expectation(description: "SDK refresh used for the same result")
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let result: JSONValue = .object([
      "status": .string("succeeded"), "result": .object(["apps": .array([])]),
    ])
    URLProtocolFixture.boundary.set { connection in
      XCTAssertEqual(connection.body, result)
      if connection.request.value(forHTTPHeaderField: "Authorization") == "Bearer cached-session" {
        old.fulfill()
        connection.replyData(
          Data("<html>Unauthorized</html>".utf8), status: 401,
          headers: ["Content-Type": "text/html"])
      } else {
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer fresh-session")
        renewed.fulfill()
        connection.reply(.object(["ok": .bool(true)]))
      }
    }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.50.0", session: session)
    let response = try await api.authenticatedRequest(
      ApiRoutes.computerUseHostState(hostId: "host"),
      body: result, timeout: 1,
      tokenProvider: { force in force ? "fresh-session" : "cached-session" })
    XCTAssertEqual(response.status, 200)
    await fulfillment(of: [old, renewed], timeout: 1, enforceOrder: true)
  }

  @MainActor
  func testAuthenticationDeadlineExplainsTransportCancellation() async throws {
    try await assertAuthenticationDeadlineExplainsTransportCancellation(refreshesToken: false)
  }

  @MainActor
  func testAuthenticationDeadlineExplainsRefreshedTransportCancellation() async throws {
    try await assertAuthenticationDeadlineExplainsTransportCancellation(refreshesToken: true)
  }

  @MainActor
  func testTokenRefreshDeadlineKeepsHeartbeatRecoveryAtInfo() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let refreshing = expectation(description: "A rejected token starts a forced SDK refresh")
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      connection.reply(.object([:]), status: 401)
    }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.55.3", session: session)
    let trace = APIRequestTrace()
    do {
      _ = try await api.authenticatedRequest(
        ApiRoutes.computerUseHostHeartbeat(hostId: "host"), body: .object([:]),
        timeout: 1, trace: trace,
        tokenProvider: { force in
          if force {
            refreshing.fulfill()
            try await Task.sleep(for: .seconds(10))
          }
          return "private-session"
        })
      XCTFail("The total budget must bound an unfinished token refresh")
    } catch let error as DesktopFailure {
      let operation = await trace.snapshot()
      XCTAssertEqual(operation.phase, .tokenRefresh)
      XCTAssertEqual(operation.deadline, .authenticatedRequest)
      XCTAssertEqual(operation.requests.map(\.status), [401])
      var diagnostics = HostRequestDiagnostics()
      diagnostics.failed(
        error: error, requests: operation.requests, retryDelay: 2, operation: operation)
      diagnostics.finish(outcome: .stopped)
    }
    await fulfillment(of: [refreshing], timeout: 1)
    let events = try collector.events()
    XCTAssertEqual(events.compactMap { $0["level"].string }, ["info", "info"])
  }

  @MainActor
  private func assertAuthenticationDeadlineExplainsTransportCancellation(refreshesToken: Bool)
    async throws
  {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let began = expectation(description: "The HTTP request reached the transport")
    let cancelled = expectation(description: "The total operation deadline cancels the transport")
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let requests = RequestCount()
    URLProtocolFixture.boundary.set { connection in
      let attempt = requests.next()
      if refreshesToken && attempt == 1 {
        connection.reply(.object([:]), status: 401)
        return
      }
      connection.whenStopped { cancelled.fulfill() }
      began.fulfill()
    }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.54.11", session: session)
    let trace = APIRequestTrace()
    do {
      _ = try await api.authenticatedRequest(
        ApiRoutes.computerUseHostHeartbeat(hostId: "host"), body: .object([:]),
        timeout: 0.15, trace: trace,
        tokenProvider: { force in force ? "refreshed-session" : "session" })
      XCTFail("The total operation must expire while its HTTP request is pending")
    } catch let error as DesktopFailure {
      XCTAssertEqual(error.code, "network_error")
      XCTAssertEqual(error.message,
        "Desktop API request timed out (POST /api/computer-use/hosts/host/heartbeat)")
      let operation = await trace.snapshot()
      var diagnostics = HostRequestDiagnostics()
      diagnostics.failed(
        error: error, requests: operation.requests, retryDelay: 2, operation: operation)
    }
    await fulfillment(of: [began, cancelled], timeout: 1, enforceOrder: true)
    let operation = await trace.snapshot()
    XCTAssertEqual(operation.phase, .httpRequest)
    XCTAssertEqual(operation.deadline, .authenticatedRequest)
    let expectedRequests = refreshesToken ? 2 : 1
    XCTAssertEqual(requests.value, expectedRequests)
    XCTAssertEqual(operation.requests.count, expectedRequests)
    XCTAssertEqual(
      operation.authentication.map(\.phase),
      refreshesToken ? [.tokenLookup, .tokenRefresh] : [.tokenLookup])
    let failed = try XCTUnwrap(collector.events().first)
    let context = failed["contexts"]["heartbeat"]["firstFailure"]["operation"]
    XCTAssertEqual(context["budgetScope"].string, "operation")
    XCTAssertEqual(context["phaseTimings"].array?.first?["phase"].string, "token_lookup")
    XCTAssertNotNil(context["durationMs"].number)
    XCTAssertNotNil(context["awakeElapsedMs"].number)
    XCTAssertNotNil(context["systemSuspendedMs"].number)
  }

  func testAuthenticationBudgetIncludesAnUnfinishedSDKRead() async throws {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      XCTFail("An unfinished token lookup must not submit a request")
      connection.reply(.object([:]))
    }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.50.0", session: session)
    let trace = APIRequestTrace()
    do {
      _ = try await api.authenticatedRequest(
        ApiRoutes.computerUseHostRegister, body: .object([:]), timeout: 0.05, trace: trace,
        tokenProvider: { _ in
          try await Task.sleep(for: .seconds(10))
          return "session"
        })
      XCTFail("SDK lookup must share the request deadline")
    } catch let error as DesktopFailure {
      XCTAssertEqual(error.code, "network_error")
    }
    let operation = await trace.snapshot()
    XCTAssertEqual(operation.phase, .tokenLookup)
    XCTAssertEqual(operation.deadline, .authenticatedRequest)
    XCTAssertEqual(operation.authentication.first?.phase, .tokenLookup)
    XCTAssertEqual(operation.authentication.first?.errorType, "CancellationError")
  }

  func testComputerLimitShowsRemovalGuidanceWithoutRevokingAccountAccess() async throws {
    let rejected = expectation(description: "Computer limit shown")
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let message = "Remove a computer before connecting another."
    URLProtocolFixture.boundary.set { connection in
      connection.reply(
        .object([
          "error": .object([
            "code": .string("COMPUTER_LIMIT_REACHED"), "message": .string(message),
          ])
        ]), status: 403)
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "1.9.1", session: session),
      executor: CommandExecutor(),
      installationId: UUID().uuidString, hostName: "Mac", version: "1.9.1",
      notifications: NotificationBoundary(),
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        if state.status == "error" {
          XCTAssertEqual(state.authorityFailure, .computerLimitReached)
          XCTAssertEqual(state.lastError, message)
          rejected.fulfill()
        }
      })
    await runtime.start()
    await fulfillment(of: [rejected], timeout: 1)
    await runtime.stop()
  }

  func testOldAPIDoesNotFallBackToHostTokenRegistration() async throws {
    let unavailable = expectation(description: "Unsupported protocol shown to user")
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      XCTAssertTrue(connection.request.url!.path.hasSuffix("/hosts/register"))
      connection.reply(.object([:]), status: 404)
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.50.0", session: session),
      executor: CommandExecutor(),
      installationId: UUID().uuidString, hostName: "Mac", version: "0.50.0",
      notifications: NotificationBoundary(),
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in if state.status == "error" { unavailable.fulfill() } })
    await runtime.start()
    await fulfillment(of: [unavailable], timeout: 1)
    await runtime.stop()
  }

  func testRemoteUpdateReachesEnabledDesktopUpdater() async {
    let connected = expectation(description: "Host subscribed")
    let requested = expectation(description: "Update requested")
    let notifications = NotificationBoundary(onStart: { connected.fulfill() })
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      if connection.request.url!.path.hasSuffix("/register") {
        XCTAssertTrue(connection.body["supportedCapabilities"].array?.contains(.string("node.update.v1")) == true)
        connection.reply(registeredHostResponse(presence: true))
      } else if connection.request.url!.path.hasSuffix("/state") {
        connection.reply(heartbeatResponse(pending: false))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: notifications, requestUpdate: { requested.fulfill() })
    await runtime.start()
    await fulfillment(of: [connected], timeout: 3)
    await notifications.requestUpdate()
    await fulfillment(of: [requested], timeout: 3)
    await runtime.stop()
  }

  func testPresenceHostSynchronizesChangesAndReconnectsWithoutIdleHeartbeat() async throws {
    let initial = expectation(description: "Presence attachment synchronizes host state")
    let changed = expectation(description: "Changed permissions are synchronized")
    let reconnected = expectation(description: "Reattachment synchronizes host state")
    let synced = RequestCount()
    let changes = RequestCount()
    let notifications = NotificationBoundary()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        var registration = registeredHostResponse()
        registration["livenessMode"] = .string("presence")
        registration["presenceOnly"] = .bool(true)
        connection.reply(registration)
      } else if path.hasSuffix("/state") {
        switch synced.next() {
        case 1, 2, 3: break
        default: XCTFail("Unchanged state must not cause another synchronization")
        }
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/connection-events") {
        connection.reply(.object([:]))
      } else if path.hasSuffix("/realtime-token") {
        connection.reply(.object(["keyName": .string("scoped-host-key")]))
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request for a presence host: \(path)")
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications, onChange: { state in
      if state.status == "online" && state.usesPresence {
        switch changes.next() {
        case 1: initial.fulfill()
        case 2: changed.fulfill()
        case 3: reconnected.fulfill()
        default: break
        }
      }
    })
    await runtime.start()
    await fulfillment(of: [initial], timeout: 3)
    let permissions = JSONValue.object(["accessibility": .bool(true), "screenRecording": .bool(true)])
    await runtime.updatePermissions(permissions)
    await fulfillment(of: [changed], timeout: 3)
    await runtime.updatePermissions(permissions)
    let token = try await notifications.renew()
    XCTAssertEqual(token["keyName"].string, "scoped-host-key")
    await notifications.reconnect()
    await fulfillment(of: [reconnected], timeout: 3)
    await runtime.stop()
  }

  @MainActor
  func testPresenceHostRecoversStateSyncAfterNotificationUnavailable() async throws {
    let unavailable = expectation(description: "Notification failure is shown as unavailable")
    let unavailableSeen = CompletionFlag()
    let recovered = expectation(description: "Reconnect synchronizes host state and returns online")
    let recoveredSeen = CompletionFlag()
    let streamStarted = expectation(description: "Notification stream is ready for events")
    let notifications = NotificationBoundary(attachedOnStart: false, onStart: { streamStarted.fulfill() })
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        XCTAssertEqual(connection.body["presenceOnly"], .bool(true))
        var registration = registeredHostResponse()
        registration["livenessMode"] = .string("presence")
        registration["presenceOnly"] = .bool(true)
        connection.reply(registration)
      } else if path.hasSuffix("/connection-events") {
        if connection.body["event"].string == "unavailable" {
          XCTAssertEqual(connection.body["reasonCode"].number, 80003)
        }
        connection.reply(.object([:]))
      } else if path.hasSuffix("/state") {
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications,
      onChange: { state in
        if state.status == "recovering" && state.lastError == "Notification connection unavailable"
          && !unavailableSeen.value
        {
          unavailableSeen.finish()
          unavailable.fulfill()
        } else if unavailableSeen.value && state.status == "online" && !recoveredSeen.value {
          recoveredSeen.finish()
          recovered.fulfill()
        }
      })
    await runtime.start()
    await fulfillment(of: [streamStarted], timeout: 3)
    await notifications.unavailable()
    await fulfillment(of: [unavailable], timeout: 3)
    await notifications.reconnect()
    await fulfillment(of: [recovered], timeout: 4)
    await runtime.stop()
  }

  func testPresenceHostPublishesPermissionChangesMadeDuringRegistration() async throws {
    let registering = expectation(description: "Registration is in flight")
    let synchronized = expectation(description: "The changed state is acknowledged")
    let pending = PendingResponse()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        pending.hold(connection)
        registering.fulfill()
      } else if path.hasSuffix("/state") {
        XCTAssertEqual(connection.body["permissions"]["accessibility"], .bool(true))
        connection.reply(heartbeatResponse(pending: false))
        synchronized.fulfill()
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: NotificationBoundary(attachedOnStart: false))
    let start = Task { await runtime.start() }
    await fulfillment(of: [registering], timeout: 3)
    await runtime.updatePermissions(.object(["accessibility": .bool(true), "screenRecording": .bool(true)]))
    var response = registeredHostResponse()
    response["livenessMode"] = .string("presence")
    pending.reply(response)
    await start.value
    await fulfillment(of: [synchronized], timeout: 3)
    await runtime.stop()
  }

  func testServiceChangeRefreshesTheDirectoryAfterAnEmptyResponse() async throws {
    let loaded = expectation(description: "Service permissions loaded")
    let saved = CompletionFlag()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path == "/api/remote-devices/directory" {
        let device = RemoteDeviceDirectory.DevicesElement(
          id: "mac", displayName: "Mac", accessAllowed: true, accessExpiresAt: nil,
          connections: [
            .init(id: "00000000-0000-0000-0000-000000000001", kind: .desktop,
                  displayName: "Mac", lastSeenAt: nil, sshDependencyIds: [])
          ],
          services: [
            .init(service: .exec, action: .allow, expiresAt: nil),
            .init(service: .fs, action: saved.value ? .deny : .ask, expiresAt: nil),
          ])
        connection.replyData(try! JSONEncoder().encode(RemoteDeviceDirectory(devices: [device])), status: 200)
      } else if path == "/api/remote-devices/mac/service-access" {
        XCTAssertEqual(connection.request.httpMethod, "PUT")
        XCTAssertEqual(connection.body, .object(["service": .string("control"), "action": .string("deny")]))
        saved.finish()
        connection.replyData(Data(), status: 204)
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: NotificationBoundary(attachedOnStart: false) {},
      enableRemoteAccessSync: true,
      onChange: { state in
        if state.accessState?.services?.last?.action == .ask { loaded.fulfill() }
      })
    await runtime.start()
    await fulfillment(of: [loaded], timeout: 3)
    let updated = try await runtime.updateAccess(.service(.control, .deny)) {
      XCTFail("Blocking access must not require verification")
    }
    XCTAssertEqual(updated.services?.map(\.action), [.allow, .deny])
    await runtime.stop()
  }

  private func startMacRequiringVerification(session: URLSession, writes: RequestCount) async -> HostRuntime {
    let loaded = expectation(description: "Mac permissions loaded")
    let initialSeen = CompletionFlag()
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path == "/api/remote-devices/directory" {
        let device = RemoteDeviceDirectory.DevicesElement(
          id: "mac", displayName: "Mac", accessAllowed: true, accessExpiresAt: nil,
          connections: [
            .init(id: "00000000-0000-0000-0000-000000000001", kind: .desktop,
                  displayName: "Mac", lastSeenAt: nil, sshDependencyIds: [])
          ],
          services: [.init(service: .mac, action: writes.value == 0 ? .ask : .allow, expiresAt: nil)])
        connection.replyData(try! JSONEncoder().encode(RemoteDeviceDirectory(devices: [device])), status: 200)
      } else if path == "/api/org/reverification" {
        XCTAssertEqual(connection.request.httpMethod, "GET")
        connection.reply(.object(["enabled": .bool(true), "required": .bool(true)]))
      } else if path == "/api/remote-devices/mac/service-access" {
        XCTAssertEqual(writes.next(), 1)
        XCTAssertEqual(connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer fresh")
        XCTAssertEqual(connection.body, .object([
          "service": .string("mac"), "action": .string("allow"), "expiresIn": .string("1h"),
        ]))
        connection.replyData(Data(), status: 204)
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: NotificationBoundary(attachedOnStart: false),
      enableRemoteAccessSync: true, tokenProvider: { $0 ? "fresh" : "cached" },
      onChange: { state in
        if state.accessState?.services?.first?.action == .ask && !initialSeen.value {
          initialSeen.finish()
          loaded.fulfill()
        }
      })
    await runtime.start()
    await fulfillment(of: [loaded], timeout: 3)
    return runtime
  }

  func testMacGrantWaitsForVerificationAndUsesFreshTokenOnce() async throws {
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let writes = RequestCount()
    let runtime = await startMacRequiringVerification(session: session, writes: writes)
    let challenges = RequestCount()
    let updated = try await runtime.updateAccess(.service(.mac, .hour)) {
      XCTAssertEqual(writes.value, 0)
      XCTAssertEqual(challenges.next(), 1)
    }
    XCTAssertEqual(challenges.value, 1)
    XCTAssertEqual(writes.value, 1)
    XCTAssertEqual(updated.services?.first?.action, .allow)
    await runtime.stop()
  }

  func testMacGrantAbortsOnCancelledOrRejectedVerification() async throws {
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let writes = RequestCount()
    let runtime = await startMacRequiringVerification(session: session, writes: writes)
    do {
      _ = try await runtime.updateAccess(.service(.mac, .hour)) { throw CancellationError() }
      XCTFail("Cancelled verification must stop the grant")
    } catch is CancellationError {}
    do {
      _ = try await runtime.updateAccess(.service(.mac, .hour)) {
        throw DesktopFailure("invalid_code", "Invalid code")
      }
      XCTFail("Rejected verification must stop the grant")
    } catch let error as DesktopFailure {
      XCTAssertEqual(error.code, "invalid_code")
    }
    XCTAssertEqual(writes.value, 0)
    await runtime.stop()
  }

  func testMacGrantCannotOutliveItsHostDuringVerification() async throws {
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let writes = RequestCount()
    let runtime = await startMacRequiringVerification(session: session, writes: writes)
    do {
      _ = try await runtime.updateAccess(.service(.mac, .hour)) { await runtime.stop() }
      XCTFail("A stopped host must not submit a grant")
    } catch is CancellationError {}
    XCTAssertEqual(writes.value, 0)
  }

  func testRemoteAccessSyncsOnRegisterRealtimeChangeAndUpdate() async throws {
    let streamStarted = expectation(description: "Notification stream started")
    let initialLoaded = expectation(description: "Initial remote device access loaded")
    let realtimeLoaded = expectation(description: "Realtime accessChanged refreshed access state")
    let updatedLoaded = expectation(description: "updateAccess published updated access state")
    let initialSeen = CompletionFlag()
    let realtimeSeen = CompletionFlag()
    let updatedSeen = CompletionFlag()
    let directoryCalls = RequestCount()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    let notifications = NotificationBoundary(attachedOnStart: false) {
      streamStarted.fulfill()
    }
    let deviceId = "00000000-0000-0000-0000-0000000000aa"
    let hostId = "00000000-0000-0000-0000-000000000001"
    let timedExpiry = RemoteDeviceAccessState.formatISO8601(Date().addingTimeInterval(3600))
    let extendedExpiry = RemoteDeviceAccessState.formatISO8601(Date().addingTimeInterval(2 * 3600))
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path == "/api/remote-devices/directory" {
        let call = directoryCalls.next()
        let allowed = call >= 2
        let expiresAt: JSONValue = call >= 2 ? .string(timedExpiry) : .null
        connection.reply(.object([
          "devices": .array([
            .object([
              "id": .string(deviceId),
              "displayName": .string("lisa"),
              "accessAllowed": .bool(allowed),
              "accessExpiresAt": expiresAt,
              "connections": .array([
                .object([
                  "id": .string(hostId),
                  "kind": .string("desktop"),
                  "displayName": .string("lisa"),
                  "lastSeenAt": .null,
                  "sshDependencyIds": .array([]),
                ])
              ]),
            ])
          ])
        ]))
      } else if path == "/api/org/reverification" {
        connection.reply(.object(["enabled": .bool(true), "required": .bool(false)]))
      } else if path == "/api/remote-devices/\(deviceId)/access" {
        XCTAssertEqual(connection.request.httpMethod, "PUT")
        XCTAssertEqual(connection.body["mode"], .string("until"))
        connection.reply(.object([
          "id": .string(deviceId),
          "displayName": .string("lisa"),
          "accessAllowed": .bool(true),
          "accessExpiresAt": .string(extendedExpiry),
        ]))
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = notificationTestRuntime(
      session: session, notifications: notifications, enableRemoteAccessSync: true,
      onChange: { state in
        guard let access = state.accessState else { return }
        if !access.accessAllowed && !initialSeen.value {
          initialSeen.finish()
          initialLoaded.fulfill()
        } else if access.accessAllowed && access.accessExpiresAt != nil && !realtimeSeen.value {
          realtimeSeen.finish()
          realtimeLoaded.fulfill()
        } else if access.accessAllowed,
          let expiresAt = access.accessExpiresAt,
          let target = RemoteDeviceAccessState.parseISO8601(extendedExpiry),
          abs(expiresAt.timeIntervalSince(target)) < 1,
          !updatedSeen.value
        {
          updatedSeen.finish()
          updatedLoaded.fulfill()
        }
      })
    await runtime.start()
    await fulfillment(of: [streamStarted, initialLoaded], timeout: 3)
    await notifications.accessChanged()
    await fulfillment(of: [realtimeLoaded], timeout: 3)
    let updated = try await runtime.updateAccess(.device(.hours2)) {
      XCTFail("A recently verified session must not prompt again")
    }
    XCTAssertTrue(updated.accessAllowed)
    await fulfillment(of: [updatedLoaded], timeout: 3)
    await runtime.stop()
  }

  func testHostReadvertisesTheTunnelAfterANodeRestart() async throws {
    let withdrawn = expectation(description: "The exited node's tunnel is withdrawn")
    let readvertised = expectation(description: "The restarted node's tunnel is advertised")
    let transitions = StateTransitions()
    let registration = RecordedBody()
    let restartedState = RecordedBody()
    let tunnel = JSONValue.string(NodeProcessManager.nodeTunnelCapability)
    // The node reports readiness only when the test emits its `ready` line.
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let session = notificationTestSession()
    // Registered first so it runs after the runtime stop below, even when an
    // assertion throws before the test reaches its own stop.
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      // The body stream can be read only once.
      let body = connection.body
      let advertisesTunnel = body["supportedCapabilities"].array?.contains(tunnel) == true
      if path.hasSuffix("/register") {
        registration.record(body)
        connection.reply(registeredHostResponse(presence: true))
      } else if path.hasSuffix("/state") {
        if !advertisesTunnel {
          transitions.notify("withdrawn", expectation: withdrawn)
        } else if transitions.hasSeen("withdrawn") {
          restartedState.record(body)
          transitions.notify("readvertised", expectation: readvertised)
        }
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/connection-events") || path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected host request: \(path)")
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, notifications: NotificationBoundary(), recorder: recorder)
    addTeardownBlock { await runtime.stop() }

    let starting = Task { await runtime.start() }
    await waitForNode("the node launch") { recorder.processes.count == 1 }
    let first = recorder.processes[0]
    first.ready()
    await starting.value

    let registered = try XCTUnwrap(registration.value)
    XCTAssertEqual(
      registered["supportedCapabilities"],
      .strings([
        NodeProcessManager.nodeTunnelCapability,
        "node.webrtc.v1",
        "node.resources.v1",
        "node.service.v1",
        "node.terminal.v1",
      ]))
    // Tunnel clients compare `welcome.nodeId` with the registered host ID.
    XCTAssertEqual(first.messages.last?["type"].string, "configure")
    XCTAssertEqual(
      first.messages.last?["hostId"].string, "00000000-0000-0000-0000-000000000001")

    // While the node is down the host stops advertising its tunnel.
    first.crash()
    await fulfillment(of: [withdrawn], timeout: 3)
    await waitForNode("the node restart") { recorder.processes.count == 2 }
    recorder.processes[1].ready()
    await fulfillment(of: [readvertised], timeout: 3)
    let restarted = try XCTUnwrap(restartedState.value)
    XCTAssertEqual(restarted["supportedCapabilities"], registered["supportedCapabilities"])

    await runtime.stop()
  }

  func testHostForwardsTunnelControlToTheNodeAndDrainsItBeforeRetiringTheHost() async throws {
    let attached = expectation(description: "Notification stream is ready for events")
    let retired = expectation(description: "The host connection is stopped")
    let drainedBeforeRetirement = CompletionFlag()
    let recorder = NodeLaunchRecorder()
    let session = notificationTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path.hasSuffix("/state") {
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/connection-events") {
        connection.reply(.object([:]))
      } else if path.hasSuffix("/stop") {
        if recorder.processes.first?.didCloseInput == true { drainedBeforeRetirement.finish() }
        retired.fulfill()
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected host request: \(path)")
        connection.reply(.object([:]))
      }
    }
    let notifications = NotificationBoundary(onStart: { attached.fulfill() })
    let runtime = nodeTestRuntime(
      session: session, notifications: notifications, recorder: recorder)
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [attached], timeout: 3)
    let node = try XCTUnwrap(recorder.processes.first)

    // The API publishes a relay grant; the node validates it and dials the relay.
    let wake: JSONValue = .object([
      "pipeId": .string(String(repeating: "p", count: 43)), "sub": .string("org_test:user_test"),
      "port": .number(1), "exp": .number(1_767_225_600), "hostSig": .string("host-signature"),
      "mode": .string("tunnel"), "relayUrl": .string("wss://pipe.okou.site"),
    ])
    await notifications.pipeWake(wake)
    await waitForNode("the forwarded tunnel wake") { node.messageTypes.contains("pipeWake") }
    XCTAssertEqual(node.messages.last, .object(["type": .string("pipeWake"), "payload": wake]))

    await notifications.agentAccessRevoked()
    await waitForNode("the forwarded agent revocation") { node.messageTypes.last == "agentAccessRevoked" }
    await notifications.accessRevoked()
    await waitForNode("the forwarded revocation") { node.messageTypes.last == "accessRevoked" }

    // Stopping sends only GOAWAY, so the node's sessions close as `shutdown`.
    let beforeStop = node.messages.count
    await runtime.stop()
    await fulfillment(of: [retired], timeout: 3)
    XCTAssertEqual(
      Array(node.messages.dropFirst(beforeStop)),
      [.object(["type": .string("goaway"), "reason": .string("shutdown")])])
    XCTAssertTrue(node.didCloseInput)
    XCTAssertTrue(
      drainedBeforeRetirement.value, "The node must drain before the host connection is retired")
  }

  private func makeV3ProofRecorder() -> (NodeLaunchRecorder, RequestCount) {
    let proofSeq = RequestCount()
    let recorder = NodeLaunchRecorder(
      automaticallyReady: true,
      tunnelV3Ready: true,
      onWrite: { message, process in
        if message["type"].string == "refreshIrohTransport" {
          let seq = proofSeq.next()
          let nowSec = Int(Date().timeIntervalSince1970)
          process.output(
            #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"proof-\#(seq)","proofTimestamp":\#(nowSec),"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#
          )
        }
      })
    return (recorder, proofSeq)
  }

  func testInvalidIrohTransportRetriesWithFreshProofAndStaysOnline() async throws {
    let online = expectation(description: "Host recovers on fresh proof retry and goes online")
    let transitions = StateTransitions()
    let (recorder, proofSeq) = makeV3ProofRecorder()
    let registerAttempts = RequestCount()
    let recordedProofs = LockedBodies()
    let session = notificationTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        let attempt = registerAttempts.next()
        recordedProofs.append(connection.body)
        if attempt == 1 {
          connection.reply(
            .object([
              "error": .object([
                "code": .string("INVALID_IROH_TRANSPORT"),
                "message": .string("Proof expired"),
              ])
            ]), status: 403)
        } else {
          connection.reply(registeredHostResponse(presence: true))
        }
      } else if path.hasSuffix("/state") {
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/connection-events") || path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, notifications: NotificationBoundary(), recorder: recorder,
      onChange: { state in
        XCTAssertNil(state.authorityFailure)
        if state.status == "online" {
          transitions.notify("online", expectation: online)
        }
      })
    addTeardownBlock { await runtime.stop() }

    await runtime.start()
    await fulfillment(of: [online], timeout: 3)

    let bodies = recordedProofs.values
    XCTAssertEqual(bodies.count, 2)
    XCTAssertEqual(bodies[0]["irohTransport"]["endpointProof"].string, "proof-1")
    XCTAssertEqual(bodies[1]["irohTransport"]["endpointProof"].string, "proof-2")
    XCTAssertGreaterThanOrEqual(proofSeq.value, 2)
    await runtime.stop()
  }

  func testPersistentInvalidIrohTransportDegradesWithoutStoppingHost() async throws {
    let online = expectation(
      description: "Host degrades without irohTransport and remains online on register and state")
    let transitions = StateTransitions()
    let (recorder, _) = makeV3ProofRecorder()
    let registerBodies = LockedBodies()
    let stateBodies = LockedBodies()
    let latestState = LockedRuntimeState()
    let session = notificationTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        let body = connection.body
        registerBodies.append(body)
        if body["irohTransport"] != .null {
          connection.reply(
            .object([
              "error": .object([
                "code": .string("INVALID_IROH_TRANSPORT"),
                "message": .string("Clock skew exceeds 300s"),
              ])
            ]), status: 403)
        } else {
          connection.reply(registeredHostResponse(presence: true))
        }
      } else if path.hasSuffix("/state") {
        let body = connection.body
        stateBodies.append(body)
        if body["irohTransport"] != .null {
          connection.reply(
            .object([
              "error": .object([
                "code": .string("INVALID_IROH_TRANSPORT"),
                "message": .string("Clock skew exceeds 300s"),
              ])
            ]), status: 403)
        } else {
          connection.reply(heartbeatResponse(pending: false))
        }
      } else if path.hasSuffix("/connection-events") || path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, notifications: NotificationBoundary(), recorder: recorder,
      onChange: { state in
        latestState.set(state)
        if state.status == "online" {
          transitions.notify("online", expectation: online)
        }
      })
    addTeardownBlock { await runtime.stop() }

    await runtime.start()
    await fulfillment(of: [online], timeout: 3)

    let reg = registerBodies.values
    XCTAssertEqual(reg.count, 3)
    XCTAssertEqual(reg[0]["irohTransport"]["endpointProof"].string, "proof-1")
    XCTAssertEqual(reg[1]["irohTransport"]["endpointProof"].string, "proof-2")
    XCTAssertEqual(reg[2]["irohTransport"], .null)
    XCTAssertTrue(
      reg[2]["supportedCapabilities"].array?.contains(
        .string(NodeProcessManager.nodeTunnelV3Capability)) == true)

    let states = stateBodies.values
    XCTAssertEqual(states.count, 3)
    XCTAssertNotEqual(states[0]["irohTransport"], .null)
    XCTAssertNotEqual(states[1]["irohTransport"], .null)
    XCTAssertEqual(states[2]["irohTransport"], .null)

    let finalState = try XCTUnwrap(latestState.value)
    XCTAssertEqual(finalState.status, "online")
    XCTAssertNil(finalState.authorityFailure)
    XCTAssertTrue(finalState.errors.contains { $0.contains("Tunnel v3 proof rejected") })
    await runtime.stop()
  }

  func testOther403StillStopsHostDuringStateSync() async throws {
    let rejected = expectation(description: "Non-iroh 403 stops the host via rejectAuthority")
    let transitions = StateTransitions()
    let (recorder, _) = makeV3ProofRecorder()
    let session = notificationTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path.hasSuffix("/state") {
        connection.reply(
          .object([
            "error": .object([
              "code": .string("FORBIDDEN"),
              "message": .string("Node credential is not authorized for this host"),
            ])
          ]), status: 403)
      } else if path.hasSuffix("/connection-events") || path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, notifications: NotificationBoundary(), recorder: recorder,
      onChange: { state in
        if state.status == "error" && state.authorityFailure == .permissionDenied {
          transitions.notify("permissionDenied", expectation: rejected)
        }
      })
    addTeardownBlock { await runtime.stop() }

    await runtime.start()
    await fulfillment(of: [rejected], timeout: 3)
    await runtime.stop()
  }

}

private final class LockedBodies: @unchecked Sendable {
  private let lock = NSLock()
  private var items: [JSONValue] = []
  func append(_ value: JSONValue) { lock.withLock { items.append(value) } }
  var values: [JSONValue] { lock.withLock { items } }
}

private final class LockedRuntimeState: @unchecked Sendable {
  private let lock = NSLock()
  private var current: RuntimeState?
  func set(_ value: RuntimeState) { lock.withLock { current = value } }
  var value: RuntimeState? { lock.withLock { current } }
}

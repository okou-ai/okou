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
  func refresh() { continuation?.yield(.refresh) }
  func accessChanged() { continuation?.yield(.accessChanged) }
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

private actor AsyncGate {
  private var released = false
  private var waiters: [CheckedContinuation<Void, Never>] = []

  func wait() async {
    if released { return }
    await withCheckedContinuation { waiters.append($0) }
  }

  func release() {
    released = true
    let pending = waiters
    waiters.removeAll()
    for waiter in pending { waiter.resume() }
  }
}

private func commandResponse(_ id: String) -> JSONValue {
  let timestamp = ISO8601DateFormatter().string(from: Date())
  return .object([
    "status": .string("command"),
    "command": .object([
      "id": .string(id), "kind": .string("directories.list"), "status": .string("running"),
      "hostId": .null, "hostName": .null, "payload": .object(["path": .string("~")]),
      "timeoutMs": .number(30_000),
      "createdAt": .string(timestamp), "claimedAt": .string(timestamp), "completedAt": .null,
    ]),
  ])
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
    tokenProvider: tokenProvider, onChange: onChange)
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

private actor SessionTokens {
  private var first = true
  func next() -> String {
    defer { first = false }
    return first ? "clerk-session" : "refreshed-clerk-session"
  }
}

private final class StateTransitions: @unchecked Sendable {
  private let lock = NSLock()
  private var seen: Set<String> = []
  private var lastHeartbeat: Date?
  func notify(_ key: String, expectation: XCTestExpectation) {
    if lock.withLock({ seen.insert(key).inserted }) { expectation.fulfill() }
  }
  func hasSeen(_ key: String) -> Bool { lock.withLock { seen.contains(key) } }
  func notifyHeartbeatWhileDraining(_ state: RuntimeState, expectation: XCTestExpectation) {
    let advanced = lock.withLock {
      let changed = state.lastHeartbeat != lastHeartbeat
      lastHeartbeat = state.lastHeartbeat
      return seen.contains("stopping") && state.busy && state.lastHeartbeat != nil && changed
    }
    if advanced { notify("heartbeat", expectation: expectation) }
  }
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

  func testIdleHostWaitsForAnotherNotificationAndKeepsHeartbeatOperational() async throws {
    let first = expectation(description: "Initial subscription checks the queue")
    let unexpected = expectation(description: "Idle host must not poll")
    unexpected.isInverted = true
    let resumed = expectation(description: "Reconnect notification checks the queue")
    let heartbeat = expectation(description: "Idle heartbeat remains operational")
    let claims = RequestCount()
    let beats = RequestCount()
    let allowRefresh = CompletionFlag()
    let notifications = NotificationBoundary()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/next") {
        if claims.next() == 1 {
          first.fulfill()
        } else if allowRefresh.value {
          resumed.fulfill()
        } else {
          unexpected.fulfill()
        }
        connection.reply(.object(["status": .string("idle")]))
      } else if path.hasSuffix("/heartbeat") {
        if beats.next() == 1 { heartbeat.fulfill() }
        connection.reply(heartbeatResponse(pending: false))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications)
    await runtime.start()
    await fulfillment(of: [first], timeout: 3)
    await fulfillment(of: [unexpected], timeout: 5.2)
    await fulfillment(of: [heartbeat], timeout: 1)
    XCTAssertEqual(claims.value, 1)
    allowRefresh.finish()
    await notifications.refresh()
    await fulfillment(of: [resumed], timeout: 1)
    await runtime.stop()
  }

  func testOneNotificationDrainsMultipleCommandsAndCoalescesNotificationsDuringReporting()
    async throws
  {
    let reporting = expectation(description: "First command waits for its completion response")
    let secondReported = expectation(description: "Second queued command is reported")
    let idle = expectation(description: "Queue is drained")
    let firstReport = PendingResponse()
    let claims = RequestCount()
    let notifications = NotificationBoundary()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/next") {
        switch claims.next() {
        case 1: connection.reply(commandResponse("first"))
        case 2: connection.reply(commandResponse("second"))
        default:
          connection.reply(.object(["status": .string("idle")]))
          idle.fulfill()
        }
      } else if path.hasSuffix("/first/complete") {
        firstReport.hold(connection)
        reporting.fulfill()
      } else if path.hasSuffix("/second/complete") {
        connection.reply(.object([:]))
        secondReported.fulfill()
      } else if path.hasSuffix("/heartbeat") {
        connection.reply(heartbeatResponse(pending: false))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications)
    await runtime.start()
    await fulfillment(of: [reporting], timeout: 3)
    for _ in 0..<20 { await notifications.refresh() }
    XCTAssertEqual(claims.value, 1, "Notifications must not create a concurrent drain")
    firstReport.reply(.object([:]))
    await fulfillment(of: [secondReported, idle], timeout: 3, enforceOrder: true)
    await runtime.stop()
  }

  func testNotificationDuringIdleResponseTriggersAnotherClaim() async throws {
    let first = expectation(description: "First claim is pending")
    let second = expectation(description: "Notification near idle is not lost")
    let pending = PendingResponse()
    let claims = RequestCount()
    let notifications = NotificationBoundary()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/next") {
        if claims.next() == 1 {
          pending.hold(connection)
          first.fulfill()
        } else {
          connection.reply(.object(["status": .string("idle")]))
          second.fulfill()
        }
      } else if path.hasSuffix("/heartbeat") {
        connection.reply(heartbeatResponse(pending: false))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications)
    await runtime.start()
    await fulfillment(of: [first], timeout: 3)
    await notifications.refresh()
    pending.reply(.object(["status": .string("idle")]))
    await fulfillment(of: [second], timeout: 1)
    await runtime.stop()
  }

  func testHeartbeatRecoversPendingCommandsWithoutAnAttachedNotificationChannel() async throws {
    let reported = expectation(description: "Heartbeat recovers the missed wakeup")
    let claims = RequestCount()
    let notifications = NotificationBoundary(attachedOnStart: false)
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/heartbeat") {
        XCTAssertEqual(claims.value, 0, "Startup must wait for attachment or a pending-work hint")
        connection.reply(heartbeatResponse(pending: true))
      } else if path.hasSuffix("/next") {
        connection.reply(
          claims.next() == 1 ? commandResponse("missed") : .object(["status": .string("idle")]))
      } else if path.hasSuffix("/complete") {
        connection.reply(.object([:]))
        reported.fulfill()
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications)
    await runtime.start()
    await fulfillment(of: [reported], timeout: 4)
    await runtime.stop()
  }

  func testFailedClaimRetriesWithoutAnotherNotification() async throws {
    let retried = expectation(description: "Failed refresh retains its retry")
    let claims = RequestCount()
    let notifications = NotificationBoundary()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/next") {
        if claims.next() == 1 {
          connection.reply(.object([:]), status: 503)
        } else {
          connection.reply(.object(["status": .string("idle")]))
          retried.fulfill()
        }
      } else if path.hasSuffix("/heartbeat") {
        connection.reply(heartbeatResponse(pending: false))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications)
    await runtime.start()
    await fulfillment(of: [retried], timeout: 4)
    XCTAssertEqual(claims.value, 2)
    await runtime.stop()
  }

  func testPresenceClaimRetryClearsRecoveryWhenQueueIsIdle() async {
    await assertPresenceClaimRecovery(withCommand: false)
  }

  func testPresenceClaimRetryClearsRecoveryBeforeExecutingACommand() async {
    await assertPresenceClaimRecovery(withCommand: true)
  }

  private func assertPresenceClaimRecovery(withCommand: Bool) async {
    let online = expectation(description: "The initial presence state is synchronized")
    let first = expectation(description: "The first claim is in flight")
    let recovering = expectation(description: "The failed claim enters recovery")
    let recovered = expectation(description: "The retry clears the displayed error and retry state")
    let reported = withCommand ? expectation(description: "A recovered command is reported") : nil
    let executing = withCommand ? expectation(description: "The recovered command executes online") : nil
    let pending = PendingResponse()
    let claims = RequestCount()
    let transitions = StateTransitions()
    let notifications = NotificationBoundary()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path.hasSuffix("/next") {
        switch claims.next() {
        case 1:
          pending.hold(connection)
          first.fulfill()
        case 2 where withCommand:
          connection.reply(commandResponse("recovered-command"))
        default:
          connection.reply(.object(["status": .string("idle")]))
        }
      } else if path.hasSuffix("/state") {
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/complete") {
        connection.reply(.object([:]))
        reported?.fulfill()
      } else if path.hasSuffix("/connection-events") || path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request for a presence host: \(path)")
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications,
      onChange: { state in
        if let executing, let command = state.commands.first, command.response == nil {
          XCTAssertEqual(state.status, "online")
          transitions.notify("executing", expectation: executing)
        }
        if state.status == "recovering" {
          XCTAssertEqual(state.lastError, "Command claim failed (HTTP 503)")
          XCTAssertEqual(state.recoveryAttempt, 1)
          XCTAssertNotNil(state.retryAt)
          transitions.notify("recovering", expectation: recovering)
        } else if state.status == "online" {
          if transitions.hasSeen("recovering") {
            XCTAssertNil(state.lastError)
            XCTAssertEqual(state.recoveryAttempt, 0)
            XCTAssertNil(state.retryAt)
            transitions.notify("recovered", expectation: recovered)
          } else {
            transitions.notify("online", expectation: online)
          }
        }
      })
    await runtime.start()
    await fulfillment(of: [online, first], timeout: 3)
    pending.reply(.object([:]), status: 503)
    await fulfillment(of: [recovering, recovered], timeout: 4, enforceOrder: true)
    if let executing { await fulfillment(of: [executing], timeout: 1) }
    if let reported { await fulfillment(of: [reported], timeout: 1) }
    await runtime.stop()
  }

  func testClaimRecoveryPreservesAnEarlierStateSynchronizationFailure() async {
    let online = expectation(description: "Initial host state is online")
    let first = expectation(description: "The first claim is in flight")
    let stateFailed = expectation(description: "State synchronization fails first")
    let claimFailed = expectation(description: "The claim then fails independently")
    let retained = expectation(description: "Claim recovery restores the outstanding state error")
    let stateRetry = expectation(description: "State synchronization retry remains in flight")
    let recovered = expectation(description: "Both operations recover before going online")
    let pendingClaim = PendingResponse()
    let pendingState = PendingResponse()
    let claims = RequestCount()
    let states = RequestCount()
    let transitions = StateTransitions()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path.hasSuffix("/state") {
        switch states.next() {
        case 1: connection.reply(heartbeatResponse(pending: false))
        case 2: connection.reply(.object([:]), status: 503)
        default:
          pendingState.hold(connection)
          stateRetry.fulfill()
        }
      } else if path.hasSuffix("/next") {
        if claims.next() == 1 {
          pendingClaim.hold(connection)
          first.fulfill()
        } else {
          connection.reply(.object(["status": .string("idle")]))
        }
      } else if path.hasSuffix("/connection-events") || path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: NotificationBoundary(),
      onChange: { state in
        if state.status == "online" {
          if transitions.hasSeen("claim-failed") {
            XCTAssertTrue(transitions.hasSeen("retained"))
            XCTAssertNil(state.lastError)
            transitions.notify("recovered", expectation: recovered)
          } else {
            transitions.notify("online", expectation: online)
          }
        } else if state.lastError == "Command claim failed (HTTP 503)" {
          transitions.notify("claim-failed", expectation: claimFailed)
        } else if state.lastError == "Host state synchronization failed (HTTP 503)" {
          XCTAssertEqual(state.status, "recovering")
          XCTAssertNotNil(state.retryAt)
          if transitions.hasSeen("claim-failed") {
            transitions.notify("retained", expectation: retained)
          } else {
            transitions.notify("state-failed", expectation: stateFailed)
          }
        }
      })
    await runtime.start()
    await fulfillment(of: [online, first], timeout: 3)
    await runtime.updatePermissions(.object(["accessibility": .bool(true)]))
    await fulfillment(of: [stateFailed], timeout: 1)
    pendingClaim.reply(.object([:]), status: 503)
    await fulfillment(of: [claimFailed, retained], timeout: 4, enforceOrder: true)
    await fulfillment(of: [stateRetry], timeout: 1)
    pendingState.reply(heartbeatResponse(pending: false))
    await fulfillment(of: [recovered], timeout: 1)
    await runtime.stop()
  }

  func testClaimRecoveryKeepsUnavailableNotificationsRecovering() async {
    let online = expectation(description: "Initial host state is online")
    let first = expectation(description: "The first claim is in flight")
    let retry = expectation(description: "The failed claim is retried")
    let unavailable = expectation(description: "Notification failure is displayed")
    let retained = expectation(description: "Successful claim leaves the notification error visible")
    let recovered = expectation(description: "Notification reattachment restores online status")
    let pending = PendingResponse()
    let claims = RequestCount()
    let released = CompletionFlag()
    let transitions = StateTransitions()
    let notifications = NotificationBoundary()
    let session = notificationTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse(presence: true))
      } else if path.hasSuffix("/next") {
        switch claims.next() {
        case 1:
          pending.hold(connection)
          first.fulfill()
        case 2:
          pending.hold(connection)
          retry.fulfill()
        default: connection.reply(.object(["status": .string("idle")]))
        }
      } else if path.hasSuffix("/state") {
        connection.reply(heartbeatResponse(pending: false))
      } else if path.hasSuffix("/connection-events") || path.hasSuffix("/stop") {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = notificationTestRuntime(session: session, notifications: notifications,
      onChange: { state in
        if state.status == "online" {
          if released.value {
            XCTAssertTrue(transitions.hasSeen("retained"))
            XCTAssertNil(state.lastError)
            transitions.notify("recovered", expectation: recovered)
          } else {
            transitions.notify("online", expectation: online)
          }
        } else if state.lastError == "Notification connection unavailable" {
          XCTAssertEqual(state.status, "recovering")
          if released.value {
            transitions.notify("retained", expectation: retained)
          } else {
            transitions.notify("unavailable", expectation: unavailable)
          }
        }
      })
    await runtime.start()
    await fulfillment(of: [online, first], timeout: 3)
    pending.reply(.object([:]), status: 503)
    await fulfillment(of: [retry], timeout: 4)
    await notifications.unavailable()
    await fulfillment(of: [unavailable], timeout: 1)
    released.finish()
    pending.reply(.object(["status": .string("idle")]))
    await fulfillment(of: [retained], timeout: 1)
    await notifications.reconnect()
    await fulfillment(of: [recovered], timeout: 1)
    await runtime.stop()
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
          registeredHostResponse())
      } else if path.hasSuffix("/next") {
        connection.reply(upgradeRequiredResponse(minimum: "0.51.0"), status: 426)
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
          XCTAssertEqual(state.minimumSupportedVersion, "0.51.0")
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

  func testStopKeepsHeartbeatAliveUntilRunningCommandIsReported() async throws {
    let transitions = StateTransitions()
    let claimReceived = expectation(description: "Server receives the initial claim request")
    let earlyHeartbeatReceived = expectation(
      description: "Heartbeat arrives before native dispatch")
    let heartbeatReceived = expectation(description: "New heartbeat arrives after admission closes")
    let began = expectation(description: "Command is visible in the UI")
    let stopping = expectation(description: "Admission is closed")
    let heartbeat = expectation(description: "Heartbeat is processed while draining")
    let reported = expectation(description: "Running command completed successfully")
    let stopped = expectation(description: "Host authorization retired after reporting")
    let pendingClaim = PendingResponse()
    let earlyHeartbeat = PendingResponse()
    let pendingHeartbeat = PendingResponse()
    let heartbeats = RequestCount()
    let dispatched = RequestCount()
    let releaseGate = AsyncGate()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    let timestamp = formatter.string(from: Date())
    let claimResponse: JSONValue = .object([
      "status": .string("command"),
      "command": .object([
        "id": .string("running"), "kind": .string("directories.list"),
        "status": .string("running"), "hostId": .null, "hostName": .null,
        "payload": .object(["path": .string("~")]), "timeoutMs": .number(60000),
        "createdAt": .string(timestamp), "claimedAt": .string(timestamp),
        "completedAt": .null,
      ]),
    ])
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/hosts/register") {
        connection.reply(
          registeredHostResponse())
      } else if path.hasSuffix("/next") {
        pendingClaim.hold(connection)
        transitions.notify("claim", expectation: claimReceived)
      } else if path.hasSuffix("/heartbeat") {
        if heartbeats.next() == 1 {
          earlyHeartbeat.hold(connection)
          transitions.notify("early-heartbeat-request", expectation: earlyHeartbeatReceived)
        } else {
          XCTAssertTrue(transitions.hasSeen("stopping"))
          pendingHeartbeat.hold(connection)
          transitions.notify("heartbeat-request", expectation: heartbeatReceived)
        }
      } else if path.hasSuffix("/complete") {
        XCTAssertEqual(dispatched.value, 1)
        XCTAssertEqual(connection.body["status"].string, "succeeded")
        XCTAssertEqual(
          connection.body["result"]["directories"].array?.first?["name"].string, "Test dir")
        connection.reply(.object([:]))
        reported.fulfill()
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
        stopped.fulfill()
      } else {
        XCTFail("Unexpected host request: \(path)")
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session),
      executor: CommandExecutor(directoryLister: { _, _ in
        _ = dispatched.next()
        await releaseGate.wait()
        return .object([
          "status": .string("succeeded"),
          "result": .object([
            "directories": .array([.object(["name": .string("Test dir"), "path": .string("/tmp/test")])])
          ]),
        ])
      }),
      installationId: UUID().uuidString,
      hostName: "Test Mac", version: "0.49.71", notifications: NotificationBoundary(),
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        transitions.notifyHeartbeatWhileDraining(state, expectation: heartbeat)
        if state.busy && state.status == "online" {
          transitions.notify("began", expectation: began)
        }
        if state.status == "stopping" { transitions.notify("stopping", expectation: stopping) }
      })
    await runtime.start()
    // Make the early-heartbeat ordering deterministic instead of depending on dispatch speed.
    await fulfillment(of: [claimReceived, earlyHeartbeatReceived], timeout: 5)
    pendingClaim.reply(claimResponse)
    await fulfillment(of: [began], timeout: 3)
    let drain = Task { await runtime.stop() }
    await fulfillment(of: [stopping], timeout: 3)
    let secondDrain = Task { await runtime.stop() }
    // A failed in-flight heartbeat must be retried after command admission closes.
    earlyHeartbeat.reply(.object([:]), status: 503)
    await fulfillment(of: [heartbeatReceived], timeout: 5)
    pendingHeartbeat.reply(heartbeatResponse(pending: false))
    await fulfillment(of: [heartbeat], timeout: 5)
    await releaseGate.release()
    await fulfillment(of: [reported, stopped], timeout: 5, enforceOrder: true)
    await drain.value
    await secondDrain.value
  }
  func testUpgradeRejectionWhileDrainingDoesNotCancelCompletion() async throws {
    let transitions = StateTransitions()
    let claimReceived = expectation(description: "Server receives the initial claim request")
    let earlyHeartbeatReceived = expectation(
      description: "Heartbeat arrives before native dispatch")
    let heartbeatReceived = expectation(description: "New heartbeat arrives after admission closes")
    let began = expectation(description: "Command is visible in the UI")
    let stopping = expectation(description: "Admission is closed")
    let heartbeat = expectation(description: "Upgrade rejection is processed while draining")
    let reported = expectation(description: "Running command completed successfully")
    let stopped = expectation(description: "Host authorization retired after reporting")
    let pendingClaim = PendingResponse()
    let earlyHeartbeat = PendingResponse()
    let pendingHeartbeat = PendingResponse()
    let heartbeats = RequestCount()
    let dispatched = RequestCount()
    let releaseGate = AsyncGate()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    let timestamp = formatter.string(from: Date())
    let claimResponse: JSONValue = .object([
      "status": .string("command"),
      "command": .object([
        "id": .string("running"), "kind": .string("directories.list"),
        "status": .string("running"), "hostId": .null, "hostName": .null,
        "payload": .object(["path": .string("~")]), "timeoutMs": .number(60000),
        "createdAt": .string(timestamp), "claimedAt": .string(timestamp),
        "completedAt": .null,
      ]),
    ])
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/hosts/register") {
        connection.reply(
          registeredHostResponse())
      } else if path.hasSuffix("/next") {
        pendingClaim.hold(connection)
        transitions.notify("claim", expectation: claimReceived)
      } else if path.hasSuffix("/heartbeat") {
        if heartbeats.next() == 1 {
          earlyHeartbeat.hold(connection)
          transitions.notify("early-heartbeat-request", expectation: earlyHeartbeatReceived)
        } else {
          XCTAssertTrue(transitions.hasSeen("stopping"))
          pendingHeartbeat.hold(connection)
          transitions.notify("heartbeat-request", expectation: heartbeatReceived)
        }
      } else if path.hasSuffix("/complete") {
        XCTAssertEqual(dispatched.value, 1)
        XCTAssertEqual(connection.body["status"].string, "succeeded")
        XCTAssertEqual(
          connection.body["result"]["directories"].array?.first?["name"].string, "Test dir")
        connection.reply(.object([:]))
        reported.fulfill()
      } else if path.hasSuffix("/stop") {
        connection.reply(.object([:]))
        stopped.fulfill()
      } else {
        XCTFail("Unexpected host request: \(path)")
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session),
      executor: CommandExecutor(directoryLister: { _, _ in
        _ = dispatched.next()
        await releaseGate.wait()
        return .object([
          "status": .string("succeeded"),
          "result": .object([
            "directories": .array([.object(["name": .string("Test dir"), "path": .string("/tmp/test")])])
          ]),
        ])
      }),
      installationId: UUID().uuidString,
      hostName: "Test Mac", version: "0.49.71", notifications: NotificationBoundary(),
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        if state.busy && state.status == "online" {
          transitions.notify("began", expectation: began)
        }
        if state.status == "stopping" {
          transitions.notify("stopping", expectation: stopping)
        }
        if transitions.hasSeen("stopping") && state.busy && state.updateRequired {
          XCTAssertEqual(state.minimumSupportedVersion, "0.51.0")
          transitions.notify("heartbeat", expectation: heartbeat)
        }
      })
    await runtime.start()
    await fulfillment(of: [claimReceived, earlyHeartbeatReceived], timeout: 5)
    pendingClaim.reply(claimResponse)
    await fulfillment(of: [began], timeout: 3)
    let drain = Task { await runtime.stop() }
    await fulfillment(of: [stopping], timeout: 3)
    let secondDrain = Task { await runtime.stop() }
    earlyHeartbeat.reply(.object([:]), status: 503)
    await fulfillment(of: [heartbeatReceived], timeout: 5)
    pendingHeartbeat.reply(upgradeRequiredResponse(minimum: "0.51.0"), status: 426)
    await fulfillment(of: [heartbeat], timeout: 5)
    await releaseGate.release()
    await fulfillment(of: [reported, stopped], timeout: 5, enforceOrder: true)
    await drain.value
    await secondDrain.value
  }
  func testStopReportsLateClaimWithoutDispatchAndUsesCurrentSessionToken() async throws {
    let next = expectation(description: "Server received a claim request")
    let stopping = expectation(description: "UI reports admission closed")
    let complete = expectation(description: "Late claim was completed")
    let stopped = expectation(description: "Host stopped after completion")
    let claim = PendingResponse()
    let tokens = SessionTokens()
    let installation = UUID().uuidString.lowercased()
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/hosts/register") {
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer clerk-session")
        XCTAssertEqual(connection.request.value(forHTTPHeaderField: "X-Client-Type"), "Desktop")
        XCTAssertEqual(connection.body["installationId"].string, installation)
        connection.reply(
          registeredHostResponse())
      } else {
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"),
          "Bearer refreshed-clerk-session")
        if path.hasSuffix("/next") {
          claim.hold(connection)
          next.fulfill()
        } else if path.hasSuffix("/complete") {
          XCTAssertEqual(connection.body["status"].string, "failed")
          XCTAssertEqual(connection.body["error"]["code"].string, "command_timeout")
          XCTAssertTrue(
            connection.body["error"]["message"].string!.contains("no action was started"))
          connection.reply(.object([:]))
          complete.fulfill()
        } else if path.hasSuffix("/stop") {
          connection.reply(.object([:]))
          stopped.fulfill()
        } else {
          connection.reply(.object([:]))
        }
      }
    }
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session),
      executor: CommandExecutor(),
      installationId: installation, hostName: "Test Mac", version: "0.49.71",
      notifications: NotificationBoundary(),
      tokenProvider: { _ in await tokens.next() },
      onChange: { state in
        if state.status == "stopping" { stopping.fulfill() }
      })
    await runtime.start()
    await fulfillment(of: [next], timeout: 3)
    let drain = Task { await runtime.stop() }
    await fulfillment(of: [stopping], timeout: 3)
    claim.reply(
      .object([
        "status": .string("command"),
        "command": .object([
          "id": .string("command-1"), "kind": .string("app.open"),
          "status": .string("running"), "hostId": .null, "hostName": .null,
          "payload": .object(["app": .string("com.apple.calculator")]), "timeoutMs": .null,
          "createdAt": .string("2026-10-07T00:00:00.000Z"), "claimedAt": .null,
          "completedAt": .null,
        ]),
      ]))
    await fulfillment(of: [complete, stopped], timeout: 3, enforceOrder: true)
    await drain.value
  }

  func testExpiredServerClaimDoesNotDispatchDirectoryListing() async throws {
    let reported = expectation(description: "Expired claim was reported")
    let idle = expectation(description: "Expired command queue was drained")
    let claims = RequestCount()
    let dispatched = RequestCount()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/hosts/register") {
        connection.reply(
          registeredHostResponse())
      } else if path.hasSuffix("/next") {
        if claims.next() == 1 {
          connection.reply(
            .object([
              "status": .string("command"),
              "command": .object([
                "id": .string("expired"), "kind": .string("directories.list"),
                "status": .string("running"), "hostId": .null, "hostName": .null,
                "payload": .object(["path": .string("~")]), "timeoutMs": .number(1000),
                "createdAt": .string("2026-10-07T00:00:00.000Z"),
                "claimedAt": .string("2026-10-07T00:00:02.000Z"), "completedAt": .null,
              ]),
            ]))
        } else {
          connection.reply(.object(["status": .string("idle")]))
          idle.fulfill()
        }
      } else if path.hasSuffix("/expired/complete") {
        XCTAssertEqual(connection.body["status"].string, "failed")
        XCTAssertEqual(connection.body["error"]["code"].string, "command_timeout")
        connection.reply(.object([:]))
        reported.fulfill()
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session),
      executor: CommandExecutor(directoryLister: { _, _ in
        _ = dispatched.next()
        return .object(["status": .string("succeeded"), "result": .object([:])])
      }),
      installationId: UUID().uuidString, hostName: "Test Mac", version: "0.49.71",
      notifications: NotificationBoundary(),
      tokenProvider: { _ in "clerk-session" }, onChange: { _ in })
    await runtime.start()
    await fulfillment(of: [reported, idle], timeout: 3)
    XCTAssertEqual(dispatched.value, 0)
    await runtime.stop()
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
      ApiRoutes.computerUseHostCommandComplete(hostId: "host", commandId: "command"),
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
      } else if path.hasSuffix("/next") {
        connection.reply(.object(["status": .string("idle")]))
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
  func testPresenceHostWaitsForNotificationRecoveryBeforeDispatching() async throws {
    let unavailable = expectation(description: "Notification failure is shown as unavailable")
    let unavailableSeen = CompletionFlag()
    let reported = expectation(description: "Recovery claims and reports the pending command")
    let claims = RequestCount()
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
        connection.reply(heartbeatResponse(pending: true))
      } else if path.hasSuffix("/next") {
        connection.reply(claims.next() == 1 ? commandResponse("after-notification-recovery") : .object(["status": .string("idle")]))
      } else if path.hasSuffix("/complete") {
        connection.reply(.object([:]))
        reported.fulfill()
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
        }
      })
    await runtime.start()
    await fulfillment(of: [streamStarted], timeout: 3)
    await notifications.unavailable()
    await fulfillment(of: [unavailable], timeout: 3)
    XCTAssertEqual(claims.value, 0)
    await notifications.reconnect()
    await fulfillment(of: [reported], timeout: 4)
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
    let updated = try await runtime.updateAccess(.hours2)
    XCTAssertTrue(updated.accessAllowed)
    await fulfillment(of: [updatedLoaded], timeout: 3)
    await runtime.stop()
  }

}

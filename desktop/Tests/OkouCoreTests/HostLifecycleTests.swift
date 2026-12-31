import Foundation
import XCTest

@testable import OkouCore

private func registeredHostResponse() -> JSONValue {
  .object([
    "hostId": .string("00000000-0000-0000-0000-000000000001"),
    "endpointId": .string(String(repeating: "a", count: 64)),
    "v3Channel": .string("host-channel"),
  ])
}

private let hostRegistration: JSONValue = .object([
  "hostId": .string("00000000-0000-0000-0000-000000000001"),
  "endpointId": .string(String(repeating: "a", count: 64)),
])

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

private func stateResponse() -> JSONValue {
  .object([
    "ok": .bool(true), "hostId": .string("00000000-0000-0000-0000-000000000001"),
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

private func hostTestSession() -> URLSession {
  let configuration = URLSessionConfiguration.ephemeral
  configuration.protocolClasses = [URLProtocolFixture.self]
  return URLSession(configuration: configuration)
}

private func hostNodeRecorder(automaticallyReady: Bool = true) -> NodeLaunchRecorder {
  NodeLaunchRecorder(automaticallyReady: automaticallyReady) { message, process in
    switch message["type"].string {
    case "refreshIrohTransport":
      process.output(#"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"proof","proofTimestamp":1234,"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#)
    case "v3Presence":
      process.output(#"{"type":"v3Request","id":"sync","route":"accessChanged"}"#)
    default: break
    }
  }
}

private func hostTestNode() -> NodeProcessManager {
  let recorder = hostNodeRecorder()
  return NodeProcessManager(launcher: { recorder.launch(onOutputLine: $0, onExit: $1) })
}

private func hostTestRuntime(
  session: URLSession, recorder: NodeLaunchRecorder = hostNodeRecorder(),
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
    node: NodeProcessManager(launcher: { output, exit in
      recorder.launch(onOutputLine: output, onExit: exit)
    }),
    installationId: UUID().uuidString, hostName: "Test Mac", version: "0.52.0",
    enableRemoteAccessSync: enableRemoteAccessSync,
    requestUpdate: requestUpdate, tokenProvider: tokenProvider, onChange: onChange)
}

/// Keeps the host lifecycle and `NodeProcessManager` real; only the node child
/// process (`NodeLaunchRecorder`) and HTTP are replaced.
private func nodeTestRuntime(
  session: URLSession, recorder: NodeLaunchRecorder,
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
    node: node,
    installationId: UUID().uuidString, hostName: "Test Mac", version: "0.56.0",
    registrationRetryDelay: .zero,
    tokenProvider: { _ in "clerk-session" }, onChange: onChange)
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
  func testStopDuringChildStartupRetiresRegistrationBeforeExit() async {
    let configured = expectation(description: "Child is waiting for readiness")
    let closing = expectation(description: "Desktop closed the child's input")
    let interrupted = expectation(description: "Startup returned while the child drains")
    let offline = expectation(description: "Host finished stopping")
    let recorder = NodeLaunchRecorder(automaticallyReady: false) { message, _ in
      if message["type"].string == "configure" { configured.fulfill() }
    }
    // Delay the OS exit notification until the interrupted startup has returned.
    let pendingExit = AsyncStream<@Sendable () -> Void>.makeStream()
    let node = NodeProcessManager(launcher: { output, exit in
      recorder.launch(onOutputLine: output, onExit: {
        pendingExit.continuation.yield(exit)
        closing.fulfill()
      })
    })
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      XCTFail("A draining child cannot register: \(connection.request.url!.path)")
      connection.reply(.object([:]), status: 503)
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.56.0", session: session),
      node: node, installationId: UUID().uuidString, hostName: "Test Mac", version: "0.56.0",
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        if state.status == "offline" { offline.fulfill() }
      })
    let starting = Task {
      await runtime.start()
      interrupted.fulfill()
    }
    await fulfillment(of: [configured], timeout: 2)
    let stopping = Task { await runtime.stop() }
    await fulfillment(of: [closing, interrupted], timeout: 2)
    pendingExit.continuation.finish()
    for await exit in pendingExit.stream { exit() }
    await starting.value
    await stopping.value
    await fulfillment(of: [offline], timeout: 2)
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
      if path.hasSuffix("/node-tunnel/v3/register") {
        pending.hold(connection)
        received.fulfill()
      } else if path == "/api/node-tunnel/v3/unregister" {
        XCTAssertEqual(connection.body, hostRegistration)
        XCTAssertFalse(finished.value)
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer clerk-session")
        retired.fulfill()
        connection.reply(.object([:]))
      } else {
        XCTFail("A stopped registration must not open a control connection: \(path)")
        connection.reply(.object([:]))
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.72", session: session),
      node: hostTestNode(),
      installationId: UUID().uuidString, hostName: "Test Mac", version: "0.49.72",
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
    let stopped = expectation(description: "Rejected endpoint is stopped with its session")
    let transitions = StateTransitions()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [URLProtocolFixture.self]
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      XCTAssertEqual(
        connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer clerk-session")
      if path.hasSuffix("/node-tunnel/v3/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/state") {
        connection.reply(upgradeRequiredResponse(minimum: "1.6.0"), status: 426)
      } else if path == "/api/node-tunnel/v3/unregister" {
        stopped.fulfill()
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected host request: \(path)")
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.50.1", session: session),
      node: hostTestNode(),
      installationId: UUID().uuidString, hostName: "Test Mac", version: "0.50.1",
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        if state.updateRequired {
          XCTAssertEqual(state.minimumSupportedVersion, "1.6.0")
          transitions.notify("rejected", expectation: rejected)
        }
      })
    await runtime.start()
    await runtime.updatePermissions(.object(["accessibility": .bool(true)]))
    await fulfillment(of: [rejected], timeout: 3)
    await runtime.stop()
    await fulfillment(of: [stopped], timeout: 3)
  }

  func testAPIBoundsAnUnfinishedStateRequest() async {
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
        ApiRoutes.nodeV3State, token: "host-token",
        body: .object([:]), timeout: 0.15)
      XCTFail("An unfinished state request must reach its total request deadline")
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

  func testAPIPreservesANativeStateTimeout() async {
    await assertNativeTimeoutAtDeadline(authenticated: false, expired: false)
  }

  func testAPIDeadlineExplainsANativeStateTimeout() async {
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
    let route = ApiRoutes.nodeV3State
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
      XCTFail("A native timeout must fail the state request")
    } catch let error as DesktopFailure {
      XCTAssertTrue(expired, "An early native timeout must retain its original error")
      XCTAssertEqual(error.code, "network_error")
      XCTAssertEqual(
        error.message,
        "Desktop API request timed out (POST /api/node-tunnel/v3/state)")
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

  func testAPIExpiresAnExhaustedStateBudget() async {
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
        ApiRoutes.nodeV3State, token: "host-token",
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

  func testAPICancelsAnUnfinishedStateRequest() async {
    for authenticated in [false, true] {
      let began = expectation(description: "Server received a state request")
      let stopped = expectation(description: "The pending state request transport was cancelled")
      URLProtocolFixture.boundary.set { connection in
        connection.whenStopped { stopped.fulfill() }
        began.fulfill()
      }
      let session = hostTestSession()
      defer { session.invalidateAndCancel() }
      let api = APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.49.71", session: session)
      let trace = APIRequestTrace()
      let request = Task {
        let route = ApiRoutes.nodeV3State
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
        XCTFail("Cancelling an unfinished state request must fail the request")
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
    let session = hostTestSession()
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
    let session = hostTestSession()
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
    let session = hostTestSession()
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
      ApiRoutes.nodeV3State,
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
  func testTokenRefreshDeadlineKeepsStateRecoveryAtInfo() async throws {
    let collector = try SentryHTTPCollector()
    addTeardownBlock { try await collector.close() }
    let refreshing = expectation(description: "A rejected token starts a forced SDK refresh")
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      connection.reply(.object([:]), status: 401)
    }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.55.3", session: session)
    let trace = APIRequestTrace()
    do {
      _ = try await api.authenticatedRequest(
        ApiRoutes.nodeV3State, body: .object([:]),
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
    let events = try await collector.events(expectedCount: 2)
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
    let clock = StateClock()
    let deadline = clock.now().advanced(by: .seconds(10))
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    let requests = RequestCount()
    URLProtocolFixture.boundary.set { connection in
      let attempt = requests.next()
      if refreshesToken && attempt == 1 {
        // The refresh and second transport must share the remaining second.
        clock.advance(.seconds(9), awake: .seconds(9))
        connection.reply(.object([:]), status: 401)
        return
      }
      connection.whenStopped {
        XCTAssertEqual(clock.now(), deadline)
        cancelled.fulfill()
      }
      began.fulfill()
    }
    let api = APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.54.11", session: session,
      now: clock.now, awakeNow: clock.awakeNow,
      sleepUntil: { until in
        await self.fulfillment(of: [began], timeout: 5)
        try Task.checkCancellation()
        XCTAssertEqual(until, deadline)
        let remaining = clock.now().duration(to: until)
        clock.advance(remaining, awake: remaining)
      })
    let trace = APIRequestTrace()
    do {
      _ = try await api.authenticatedRequest(
        ApiRoutes.nodeV3State, body: .object([:]),
        timeout: 10, trace: trace,
        tokenProvider: { force in force ? "refreshed-session" : "session" })
      XCTFail("The total operation must expire while its HTTP request is pending")
    } catch let error as DesktopFailure {
      XCTAssertEqual(error.code, "network_error")
      XCTAssertEqual(error.message,
        "Desktop API request timed out (POST /api/node-tunnel/v3/state)")
      let operation = await trace.snapshot()
      var diagnostics = HostRequestDiagnostics()
      diagnostics.failed(
        error: error, requests: operation.requests, retryDelay: 2, operation: operation)
    }
    await fulfillment(of: [cancelled], timeout: 1)
    let operation = await trace.snapshot()
    XCTAssertEqual(operation.phase, .httpRequest)
    XCTAssertEqual(operation.deadline, .authenticatedRequest)
    let expectedRequests = refreshesToken ? 2 : 1
    XCTAssertEqual(requests.value, expectedRequests)
    XCTAssertEqual(operation.requests.count, expectedRequests)
    if refreshesToken { XCTAssertEqual(operation.requests.first?.status, 401) }
    XCTAssertEqual(operation.requests.last?.timing.duration, .seconds(refreshesToken ? 1 : 10))
    XCTAssertEqual(
      operation.authentication.map(\.phase),
      refreshesToken ? [.tokenLookup, .tokenRefresh] : [.tokenLookup])
    let events = try await collector.events(expectedCount: 1)
    let failed = try XCTUnwrap(events.first)
    let context = failed["contexts"]["hostRequest"]["firstFailure"]["operation"]
    XCTAssertEqual(context["budgetScope"].string, "operation")
    XCTAssertEqual(
      context["phaseTimings"].array?.compactMap { $0["phase"].string },
      refreshesToken ? ["token_lookup", "token_refresh"] : ["token_lookup"])
    XCTAssertEqual(context["durationMs"].number, 10_000)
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
        ApiRoutes.nodeV3Register, body: .object([:]), timeout: 0.05, trace: trace,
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
    let session = hostTestSession()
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
      node: hostTestNode(),
      installationId: UUID().uuidString, hostName: "Mac", version: "1.9.1",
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
      XCTAssertTrue(connection.request.url!.path.hasSuffix("/node-tunnel/v3/register"))
      connection.reply(.object([:]), status: 404)
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.50.0", session: session),
      node: hostTestNode(),
      installationId: UUID().uuidString, hostName: "Mac", version: "0.50.0",
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in if state.status == "error" { unavailable.fulfill() } })
    await runtime.start()
    await fulfillment(of: [unavailable], timeout: 1)
    await runtime.stop()
  }

  func testRemoteUpdateReachesEnabledDesktopUpdater() async {
    let recorder = hostNodeRecorder()
    let requested = expectation(description: "Update requested")

    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      if connection.request.url!.path.hasSuffix("/register") {
        XCTAssertTrue(connection.body["supportedCapabilities"].array?.contains(.string("node.update.v1")) == true)
        connection.reply(registeredHostResponse())
      } else if connection.request.url!.path.hasSuffix("/state") {
        connection.reply(stateResponse())
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = hostTestRuntime(
      session: session, recorder: recorder, requestUpdate: { requested.fulfill() })
    await runtime.start()
    await waitForNode("v3Presence") { recorder.processes.first?.messageTypes.contains("v3Presence") == true }
    recorder.processes.first?.output(#"{"type":"v3Request","id":"request","route":"updateRequested"}"#)
    await fulfillment(of: [requested], timeout: 3)
    await runtime.stop()
  }

  func testPresenceReadyPublishesOnlineAndDrainsTheChildOnStop() async throws {
    let recorder = hostNodeRecorder()
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    let ready = expectation(description: "Socket is online")
    let transitions = StateTransitions()
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/state") {
        connection.reply(stateResponse())
      } else if path == "/api/node-tunnel/v3/unregister" {
        XCTAssertTrue(recorder.processes.first?.didCloseInput == true)
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request")
      }
    }
    let runtime = hostTestRuntime(session: session, recorder: recorder, onChange: { state in
      if state.status == "online" { transitions.notify("online", expectation: ready) }
    })
    await runtime.start()
    await waitForNode("v3Presence") { recorder.processes.first?.messageTypes.contains("v3Presence") == true }
    let child = try XCTUnwrap(recorder.processes.first)
    XCTAssertFalse(transitions.hasSeen("online"))
    child.output(#"{"type":"v3Request","id":"ready","route":"v3Ready"}"#)
    await fulfillment(of: [ready], timeout: 3)
    await runtime.stop()
    XCTAssertTrue(child.didCloseInput)
  }

  func testPresenceReadyAnnouncesLiveAgentsForTheRegisteredEndpoint() async throws {
    let recorder = hostNodeRecorder()
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    let hostId = try XCTUnwrap(hostRegistration["hostId"].string)
    let published = expectation(description: "Published the first session")
    let announced = expectation(description: "Announced the ready endpoint")
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/state") {
        connection.reply(stateResponse())
        if connection.body["hasLocalAgentSession"] == .bool(true) { published.fulfill() }
      } else if path.hasSuffix("/agent-ready") {
        XCTAssertEqual(path, "/api/computer-use/hosts/\(hostId)/agent-ready")
        XCTAssertEqual(connection.body["endpointId"], hostRegistration["endpointId"])
        connection.reply(.object(["ok": .bool(true)]))
        announced.fulfill()
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = hostTestRuntime(session: session, recorder: recorder)
    await runtime.start()
    await waitForNode("v3Presence") { recorder.processes.first?.messageTypes.contains("v3Presence") == true }
    let child = try XCTUnwrap(recorder.processes.first)
    child.output(#"{"type":"agentPresence","hasLocalAgentSession":true}"#)
    await fulfillment(of: [published], timeout: 3)
    child.output(#"{"type":"v3Request","id":"ready","route":"v3Ready"}"#)
    await fulfillment(of: [announced], timeout: 3)
    await runtime.stop()
  }

  func testPresenceHostPublishesPermissionChangesMadeDuringRegistration() async throws {
    let registering = expectation(description: "Registration is in flight")
    let synchronized = expectation(description: "The changed state is acknowledged")
    let pending = PendingResponse()
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        pending.hold(connection)
        registering.fulfill()
      } else if path.hasSuffix("/state") {
        let body = connection.body
        XCTAssertEqual(body["permissions"]["accessibility"], .bool(true))
        XCTAssertEqual(body["hostId"], hostRegistration["hostId"])
        XCTAssertEqual(body["endpointId"], hostRegistration["endpointId"])
        connection.reply(stateResponse())
        synchronized.fulfill()
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = hostTestRuntime(session: session)
    let start = Task { await runtime.start() }
    await fulfillment(of: [registering], timeout: 3)
    await runtime.updatePermissions(.object(["accessibility": .bool(true), "screenRecording": .bool(true)]))
    let response = registeredHostResponse()
    pending.reply(response)
    await start.value
    await fulfillment(of: [synchronized], timeout: 3)
    await runtime.stop()
  }

  func testServiceChangeRefreshesTheDirectoryAfterAnEmptyResponse() async throws {
    let loaded = expectation(description: "Service permissions loaded")
    let saved = CompletionFlag()
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path == "/api/remote-devices/directory" {
        let device = RemoteDeviceDirectory.DevicesElement(
          id: "mac", displayName: "Mac", accessAllowed: true, accessExpiresAt: nil,
          connections: [
            .init(id: "00000000-0000-0000-0000-000000000001", kind: .desktop,
                  displayName: "Mac", lastSeenAt: nil)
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
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = hostTestRuntime(
      session: session,
      enableRemoteAccessSync: true,
      onChange: { state in
        if state.accessState?.services.last?.action == .ask { loaded.fulfill() }
      })
    await runtime.start()
    await fulfillment(of: [loaded], timeout: 3)
    let updated = try await runtime.updateAccess(.deny) {
      XCTFail("Blocking access must not require verification")
    }
    XCTAssertEqual(updated.services.map(\.action), [.allow, .deny])
    await runtime.stop()
  }

  private func startMacRequiringVerification(session: URLSession, writes: RequestCount) async -> HostRuntime {
    let loaded = expectation(description: "Mac permissions loaded")
    let initialSeen = CompletionFlag()
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path == "/api/remote-devices/directory" {
        let device = RemoteDeviceDirectory.DevicesElement(
          id: "mac", displayName: "Mac", accessAllowed: true, accessExpiresAt: nil,
          connections: [
            .init(id: "00000000-0000-0000-0000-000000000001", kind: .desktop,
                  displayName: "Mac", lastSeenAt: nil)
          ],
          services: [.init(service: .exec, action: writes.value == 0 ? .ask : .allow, expiresAt: nil)])
        connection.replyData(try! JSONEncoder().encode(RemoteDeviceDirectory(devices: [device])), status: 200)
      } else if path == "/api/org/reverification" {
        XCTAssertEqual(connection.request.httpMethod, "GET")
        connection.reply(.object(["enabled": .bool(true), "required": .bool(true)]))
      } else if path == "/api/remote-devices/mac/service-access" {
        XCTAssertEqual(writes.next(), 1)
        XCTAssertEqual(connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer fresh")
        XCTAssertEqual(connection.body, .object([
          "service": .string("control"), "action": .string("allow"), "expiresIn": .string("1h"),
        ]))
        connection.replyData(Data(), status: 204)
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = hostTestRuntime(
      session: session,
      enableRemoteAccessSync: true, tokenProvider: { $0 ? "fresh" : "cached" },
      onChange: { state in
        if state.accessState?.services.first?.action == .ask && !initialSeen.value {
          initialSeen.finish()
          loaded.fulfill()
        }
      })
    await runtime.start()
    await fulfillment(of: [loaded], timeout: 3)
    return runtime
  }

  func testMacGrantWaitsForVerificationAndUsesFreshTokenOnce() async throws {
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    let writes = RequestCount()
    let runtime = await startMacRequiringVerification(session: session, writes: writes)
    let challenges = RequestCount()
    let updated = try await runtime.updateAccess(.hour) {
      XCTAssertEqual(writes.value, 0)
      XCTAssertEqual(challenges.next(), 1)
    }
    XCTAssertEqual(challenges.value, 1)
    XCTAssertEqual(writes.value, 1)
    XCTAssertEqual(updated.services.first?.action, .allow)
    await runtime.stop()
  }

  func testMacGrantAbortsOnCancelledOrRejectedVerification() async throws {
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    let writes = RequestCount()
    let runtime = await startMacRequiringVerification(session: session, writes: writes)
    do {
      _ = try await runtime.updateAccess(.hour) { throw CancellationError() }
      XCTFail("Cancelled verification must stop the grant")
    } catch is CancellationError {}
    do {
      _ = try await runtime.updateAccess(.hour) {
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
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }
    let writes = RequestCount()
    let runtime = await startMacRequiringVerification(session: session, writes: writes)
    do {
      _ = try await runtime.updateAccess(.hour) { await runtime.stop() }
      XCTFail("A stopped host must not submit a grant")
    } catch is CancellationError {}
    XCTAssertEqual(writes.value, 0)
  }

  func testRemoteAccessSyncsOnRegisterRealtimeChangeAndUpdate() async throws {
    let recorder = hostNodeRecorder()
    let initialLoaded = expectation(description: "Initial remote device access loaded")
    let realtimeLoaded = expectation(description: "Realtime accessChanged refreshed access state")
    let updatedLoaded = expectation(description: "updateAccess published updated access state")
    let initialSeen = CompletionFlag()
    let realtimeSeen = CompletionFlag()
    let updatedSeen = CompletionFlag()
    let directoryCalls = RequestCount()
    let session = hostTestSession()
    defer { session.invalidateAndCancel() }

    let deviceId = "00000000-0000-0000-0000-0000000000aa"
    let connectionId = "00000000-0000-0000-0000-000000000001"
    let timedExpiry = Date().addingTimeInterval(3600).ISO8601Format()
    let saved = CompletionFlag()
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path == "/api/remote-devices/directory" {
        let call = directoryCalls.next()
        let allowed = saved.value || call >= 2
        let expiresAt: JSONValue = allowed && !saved.value ? .string(timedExpiry) : .null
        connection.reply(.object([
          "devices": .array([
            .object([
              "id": .string(deviceId),
              "displayName": .string("lisa"),
              "accessAllowed": .bool(allowed),
              "accessExpiresAt": expiresAt,
              "services": .array([.object([
                "service": .string("exec"), "action": .string(allowed ? "allow" : "ask"),
                "expiresAt": expiresAt,
              ])]),
              "connections": .array([
                .object([
                  "id": .string(connectionId),
                  "kind": .string("desktop"),
                  "displayName": .string("lisa"),
                  "lastSeenAt": .null,
                ])
              ]),
            ])
          ])
        ]))
      } else if path == "/api/org/reverification" {
        connection.reply(.object(["enabled": .bool(true), "required": .bool(false)]))
      } else if path == "/api/remote-devices/\(deviceId)/service-access" {
        XCTAssertEqual(connection.request.httpMethod, "PUT")
        XCTAssertEqual(connection.body, .object([
          "service": .string("control"), "action": .string("allow"), "expiresIn": .string("always"),
        ]))
        saved.finish()
        connection.replyData(Data(), status: 204)
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = hostTestRuntime(
      session: session, recorder: recorder, enableRemoteAccessSync: true,
      onChange: { state in
        guard let access = state.accessState else { return }
        if access.phase() == .off && !initialSeen.value {
          initialSeen.finish()
          initialLoaded.fulfill()
        } else if case .timed = access.phase(), !realtimeSeen.value {
          realtimeSeen.finish()
          realtimeLoaded.fulfill()
        } else if access.phase() == .always && !updatedSeen.value {
          updatedSeen.finish()
          updatedLoaded.fulfill()
        }
      })
    await runtime.start()
    await fulfillment(of: [initialLoaded], timeout: 3)
    await waitForNode("v3Presence") { recorder.processes.first?.messageTypes.contains("v3Presence") == true }
    recorder.processes.first?.output(#"{"type":"v3Request","id":"request","route":"accessChanged"}"#)
    await fulfillment(of: [realtimeLoaded], timeout: 3)
    let updated = try await runtime.updateAccess(.always) {
      XCTFail("A recently verified session must not prompt again")
    }
    XCTAssertEqual(updated.phase(), .always)
    await fulfillment(of: [updatedLoaded], timeout: 3)
    await runtime.stop()
  }

  func testReplacementChildJoinsItsOwnChannelDespiteAnEarlierStateFailure() async throws {
    let session = hostTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    let first = String(repeating: "a", count: 64)
    let second = String(repeating: "b", count: 64)
    let crashes = RequestCount()
    let recorder = NodeLaunchRecorder(automaticallyReady: true) { message, process in
      if message["type"].string == "refreshIrohTransport" {
        let endpoint = crashes.value == 0 ? first : second
        process.output(
          #"{"type":"irohTransport","irohTransport":{"endpointId":"\#(endpoint)","endpointProof":"proof","proofTimestamp":1234,"relayUrls":[],"directAddrs":[]}}"#)
      }
    }
    let hostId = "00000000-0000-0000-0000-000000000001"
    let pending = PendingResponse()
    let syncing = expectation(description: "The first endpoint is synchronizing")
    let stopped = expectation(description: "The replacement endpoint is withdrawn")
    URLProtocolFixture.boundary.set { request in
      let path = request.request.url!.path
      let body = request.body
      if path.hasSuffix("/register") {
        let transport = body["irohTransport"]
        XCTAssertEqual(transport["endpointRegistration"], .bool(true))
        let endpoint = transport["endpointId"]
        request.reply(.object([
          "hostId": .string(hostId), "endpointId": endpoint, "v3Channel": endpoint,
        ]))
      } else if path.hasSuffix("/state") {
        XCTAssertEqual(body["endpointId"], .string(first))
        XCTAssertEqual(body["irohTransport"]["endpointId"], .string(first))
        pending.hold(request)
        syncing.fulfill()
      } else if path.hasSuffix("/unregister") {
        XCTAssertEqual(body, .object(["hostId": .string(hostId), "endpointId": .string(second)]))
        stopped.fulfill()
        request.reply(.object([:]))
      } else {
        XCTFail("Unexpected request \(path)")
        request.reply(.object([:]), status: 404)
      }
    }
    let node = NodeProcessManager(
      launcher: { recorder.launch(onOutputLine: $0, onExit: $1) },
      restartPolicy: NodeRestartPolicy(initialDelay: .zero))
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://api.example.test")!, version: "0.56.0", session: session),
      node: node, installationId: UUID().uuidString, hostName: "Test Mac", version: "0.56.0",
      tokenProvider: { _ in "clerk-session" }, onChange: { _ in })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    let previous = try XCTUnwrap(recorder.processes.first)
    XCTAssertTrue(previous.messages.contains { $0["channel"].string == first })
    await runtime.refreshIrohRelay()
    await fulfillment(of: [syncing], timeout: 3)
    _ = crashes.next()
    previous.crash()
    await waitForNode("replacement launch") { recorder.processes.count == 2 }
    let ready = await node.start()
    XCTAssertTrue(ready)
    let advertised = await node.freshIrohTransport()
    XCTAssertEqual(advertised?["endpointId"].string, second)
    await runtime.refreshAdvertisement()
    pending.reply(.object([:]), status: 503)
    await waitForNode("replacement presence") {
      recorder.processes.count == 2 && recorder.processes[1].messages.contains { $0["channel"].string == second }
    }
    let replacement = try XCTUnwrap(recorder.processes.last)
    XCTAssertEqual(replacement.messages.compactMap { $0["channel"].string }, [second])
    await runtime.stop()
    await fulfillment(of: [stopped], timeout: 3)
  }

  func testHostReadvertisesTheTunnelAfterANodeRestart() async throws {
    let withdrawn = expectation(description: "The exited node's tunnel is withdrawn")
    let readvertised = expectation(description: "The restarted node's tunnel is advertised")
    let transitions = StateTransitions()
    let registration = RecordedBody()
    let restartedState = RecordedBody()
    let tunnel = JSONValue.string(NodeProcessManager.nodeTunnelV3Capability)
    // The node reports readiness only when the test emits its `ready` line.
    let recorder = hostNodeRecorder(automaticallyReady: false)
    let session = hostTestSession()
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
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/state") {
        if !advertisesTunnel {
          transitions.notify("withdrawn", expectation: withdrawn)
        } else if transitions.hasSeen("withdrawn") {
          restartedState.record(body)
          transitions.notify("readvertised", expectation: readvertised)
        }
        connection.reply(stateResponse())
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected host request: \(path)")
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, recorder: recorder)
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
        "node.resources.v1",
        "node.service.v1",
        "node.terminal.v1",
        "node.agent-pty.v1",
        NodeProcessManager.nodeTunnelV3Capability,
        "node.v3.presence.v1",
      ]))
    // Tunnel clients compare `welcome.nodeId` with the registered connection ID.
    let configuration = first.messages.last { $0["type"].string == "configure" }
    XCTAssertEqual(
      configuration?["hostId"].string, "00000000-0000-0000-0000-000000000001")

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
  private func makeV3ProofRecorder() -> (NodeLaunchRecorder, RequestCount) {
    let proofSeq = RequestCount()
    let recorder = NodeLaunchRecorder(
      automaticallyReady: true,
      onWrite: { message, process in
        if message["type"].string == "refreshIrohTransport" {
          let seq = proofSeq.next()
          let nowSec = Int(Date().timeIntervalSince1970)
          process.output(
            #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"proof-\#(seq)","proofTimestamp":\#(nowSec),"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#
          )
        } else if message["type"].string == "v3Presence" {
          process.output(#"{"type":"v3Request","id":"ready","route":"v3Ready"}"#)
        }
      })
    return (recorder, proofSeq)
  }

  func testInvalidIrohTransportReportsRegistrationFailure() async throws {
    let rejected = expectation(description: "Registration reports invalid proof")
    let (recorder, _) = makeV3ProofRecorder()
    let session = hostTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      if connection.request.url!.path.hasSuffix("/register") {
        connection.reply(
          .object([
            "error": .object([
              "code": .string("INVALID_IROH_TRANSPORT"),
              "message": .string("Proof expired"),
            ])
          ]), status: 403)
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, recorder: recorder,
      onChange: { state in
        if state.status == "error" {
          XCTAssertNil(state.authorityFailure)
          rejected.fulfill()
        }
      })
    await runtime.start()
    await fulfillment(of: [rejected], timeout: 3)
    await runtime.stop()
  }

  func testRegistrationRecoversFrom503WithoutAnotherSessionEvent() async throws {
    let online = expectation(description: "Retry joins presence")
    let transitions = StateTransitions()
    let (recorder, _) = makeV3ProofRecorder()
    let session = hostTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    let registrations = RequestCount()
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        if registrations.next() == 1 {
          connection.reply(.object([:]), status: 503)
        } else {
          connection.reply(registeredHostResponse())
        }
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
      }
    }
    let runtime = nodeTestRuntime(
      session: session, recorder: recorder,
      onChange: { state in
        if state.status == "online" { transitions.notify("online", expectation: online) }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [online], timeout: 3)
    XCTAssertEqual(registrations.value, 2)
    XCTAssertEqual(recorder.processes.count, 2)
  }

  func testHostFetchesPublicTicketKeysFromItsOwnPreviewWithoutSendingClerkCredentials() async throws {
    let online = expectation(description: "Host joined presence")
    let transitions = StateTransitions()
    let (recorder, _) = makeV3ProofRecorder()
    let session = hostTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    let attempts = RequestCount()
    let publicKeys: JSONValue = .object([
      "keys": .array([.object(["kid": .string("test"), "publicKey": .string("test-public-key")])])
    ])
    URLProtocolFixture.boundary.set { connection in
      let request = connection.request
      let path = request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path == "/api/node-tunnel/keys" {
        XCTAssertEqual(request.httpMethod, "GET")
        XCTAssertEqual(request.url?.host, "pr-123-api.omby.ai")
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
        XCTAssertEqual(request.value(forHTTPHeaderField: ServiceOrigin.previewHeader), "preview-only")
        XCTAssertNil(request.httpBody)
        if attempts.next() == 1 {
          connection.reply(.object(["error": .string("server message")]), status: 403)
        } else {
          connection.reply(publicKeys)
        }
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = HostRuntime(
      api: APIClient(
        baseURL: URL(string: "https://pr-123-api.omby.ai")!, version: "0.56.0", session: session,
        previewCredential: "preview-only"),
      node: NodeProcessManager(launcher: { output, exit in
        recorder.launch(onOutputLine: output, onExit: exit)
      }),
      installationId: UUID().uuidString, hostName: "Test Mac", version: "0.56.0",
      tokenProvider: { _ in "clerk-session" },
      onChange: { state in
        if state.status == "online" { transitions.notify("online", expectation: online) }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [online], timeout: 3)
    let node = try XCTUnwrap(recorder.processes.first)
    for (id, expected) in [("first", JSONValue.null), ("second", publicKeys)] {
      node.output(#"{"type":"v3Request","id":"\#(id)","route":"ticket-keys"}"#)
      await waitForNode("key response") {
        node.messages.contains { $0["type"].string == "v3Response" && $0["id"].string == id }
      }
      let reply = try XCTUnwrap(node.messages.first { $0["id"].string == id })
      XCTAssertEqual(reply, .object(["type": .string("v3Response"), "id": .string(id), "body": expected]))
    }
    XCTAssertEqual(attempts.value, 2)
    XCTAssertFalse(node.messageTypes.contains("accessRevoked"))
  }

  func testRejectedPresenceRenewalRetiresTheHostAfterClerkRefresh() async throws {
    let online = expectation(description: "Host joined presence")
    let rejected = expectation(description: "Renewal reports a rejected session")
    let transitions = StateTransitions()
    let (recorder, _) = makeV3ProofRecorder()
    let session = hostTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    let renewals = RequestCount()
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path == "/api/node-tunnel/v3/realtime-token" {
        XCTAssertEqual(connection.body, hostRegistration)
        let expected = renewals.next() == 1 ? "cached" : "refreshed"
        XCTAssertEqual(
          connection.request.value(forHTTPHeaderField: "Authorization"), "Bearer \(expected)")
        connection.reply(.object([:]), status: 401)
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        XCTFail("Unexpected request: \(path)")
        connection.reply(.object([:]), status: 404)
      }
    }
    let runtime = hostTestRuntime(
      session: session, recorder: recorder,
      tokenProvider: { $0 ? "refreshed" : "cached" },
      onChange: { state in
        if state.status == "online" {
          transitions.notify("online", expectation: online)
        } else if state.authorityFailure == .authentication {
          transitions.notify("rejected", expectation: rejected)
        }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [online], timeout: 3)
    let node = try XCTUnwrap(recorder.processes.first)
    node.output(#"{"type":"v3Request","id":"renew","route":"realtime-token"}"#)
    await fulfillment(of: [rejected], timeout: 3)
    XCTAssertEqual(renewals.value, 2)
    XCTAssertTrue(node.messageTypes.contains("accessRevoked"))
  }

  func testAccessCheckKeepsTheHostThrough503AndRevokesItOn403() async throws {
    let online = expectation(description: "Host joined presence")
    let denied = expectation(description: "API revoked host access")
    let transitions = StateTransitions()
    let checks = RequestCount()
    let (recorder, _) = makeV3ProofRecorder()
    let session = hostTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/v3-access") {
        connection.reply(.object([:]), status: checks.next() == 1 ? 503 : 403)
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, recorder: recorder,
      onChange: { state in
        if state.status == "online" {
          transitions.notify("online", expectation: online)
        } else if state.authorityFailure == .permissionDenied {
          transitions.notify("denied", expectation: denied)
        }
      })
    addTeardownBlock { await runtime.stop() }
    await runtime.start()
    await fulfillment(of: [online], timeout: 3)
    let node = try XCTUnwrap(recorder.processes.first)
    node.output(#"{"type":"v3Request","id":"first","route":"v3-access"}"#)
    await waitForNode("temporary access failure") {
      node.messages.contains { $0["type"].string == "v3Response" && $0["id"].string == "first" }
    }
    node.output(#"{"type":"v3Request","id":"second","route":"v3-access"}"#)
    await fulfillment(of: [denied], timeout: 3)
    XCTAssertTrue(node.messageTypes.contains("accessRevoked"))
  }

  func testOther403StillStopsHostDuringStateSync() async throws {
    let online = expectation(description: "Host comes online before state sync 403")
    let rejected = expectation(description: "Non-iroh 403 stops the host via rejectAuthority")
    let transitions = StateTransitions()
    let (recorder, _) = makeV3ProofRecorder()
    let session = hostTestSession()
    addTeardownBlock { session.invalidateAndCancel() }
    URLProtocolFixture.boundary.set { connection in
      let path = connection.request.url!.path
      if path.hasSuffix("/register") {
        connection.reply(registeredHostResponse())
      } else if path.hasSuffix("/state") {
        connection.reply(
          .object([
            "error": .object([
              "code": .string("FORBIDDEN"),
              "message": .string("Node credential is not authorized for this host"),
            ])
          ]), status: 403)
      } else if path == "/api/node-tunnel/v3/unregister" {
        connection.reply(.object([:]))
      } else {
        connection.reply(.object([:]))
      }
    }
    let runtime = nodeTestRuntime(
      session: session, recorder: recorder,
      onChange: { state in
        if state.status == "online" {
          transitions.notify("online", expectation: online)
        } else if state.status == "error" && state.authorityFailure == .permissionDenied {
          transitions.notify("permissionDenied", expectation: rejected)
        }
      })
    addTeardownBlock { await runtime.stop() }

    await runtime.start()
    await fulfillment(of: [online], timeout: 3)
    await runtime.refreshIrohRelay()
    await fulfillment(of: [rejected], timeout: 3)
    await runtime.stop()
  }
}

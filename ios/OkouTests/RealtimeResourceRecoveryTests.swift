import Ably.Private
import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class LiveWorkspaceTests: XCTestCase {
  private let subscriptions = XCTestExpectation(description: "Member and workspace subscriptions")
  private let presence = ProtocolProbe()
  private let user = UUID().uuidString
  private let workspace = UUID().uuidString
  private var reconnectDelay: TimeInterval = 60
  private var ready: XCTestExpectation?
  private var offline: XCTestExpectation?
  private var changes = [ChatInvalidation]()
  private var received: ((ChatInvalidation) -> Void)?
  private lazy var wire = RealtimeSocketFixture(
    clientID: user, workspaceID: workspace,
    onSubscriptions: { [subscriptions] in subscriptions.fulfill() },
    onPresenceEnter: { [presence] in presence.observe() })
  private lazy var live = RealtimeService(
    userID: user, workspaceID: workspace, tokenProvider: { "fixture.jwt.token" },
    onChange: { [weak self] event in
      self?.changes.append(event)
      self?.received?(event)
    },
    onConnection: { [weak self] status in
      switch status {
      case .connected:
        self?.ready?.fulfill()
        self?.ready = nil
      case .unavailable:
        self?.offline?.fulfill()
        self?.offline = nil
      default: break
      }
    },
    createRealtime: { [wire, reconnectDelay] options in
      let transport = FixtureTransport(server: wire)
      options.testOptions.transportFactory = transport
      options.testOptions.httpExecutor = transport
      options.testOptions.reachabilityClass = FixtureReachability.self
      options.testOptions.disableLocalDevice = true
      options.realtimeHost = "realtime.invalid"
      options.restHost = "rest.invalid"
      options.useBinaryProtocol = false
      options.fallbackHosts = []
      options.disconnectedRetryTimeout = reconnectDelay
      return ARTRealtime(options: options)
    })

  private func connect() async throws {
    addTeardownBlock { @MainActor [live, wire] in
      live.stop()
      wire.stop()
    }
    let attached = expectation(description: "Live updates available")
    ready = attached
    live.start()
    await fulfillment(of: [subscriptions], timeout: 3)
    try wire.attached(wire.memberChannel)
    XCTAssertFalse(live.hasContinuousSubscription)
    try wire.attached(wire.workspaceChannel)
    await fulfillment(of: [attached], timeout: 3)
  }

  func testHistoryCatchUpStartsOnceEvenWhenMemberDataIsAvailableFirst() async throws {
    try await connect()
    live.start()
    XCTAssertEqual(changes, [.initialSubscriptions])
    XCTAssertTrue(live.hasContinuousSubscription)
    live.stop()
    XCTAssertFalse(live.hasContinuousSubscription)
  }

  func testForegroundPresenceCanSuppressPushWithoutReopeningTheConversation() async throws {
    try await connect()
    let visible = expectation(description: "Foreground presence reached the server")
    presence.expect(visible)
    live.setForeground(true)
    await fulfillment(of: [visible], timeout: 3)
    XCTAssertTrue(live.hasContinuousSubscription)
    XCTAssertEqual(changes, [.initialSubscriptions])
  }

  func testMemberPreferenceUpdateReachesTheNextChat() async throws {
    let choice = Mutex("codex-model")
    let server = ChatHTTPFixture.api { request in
      var response = try ModelHTTPFixtures.response(request)
      if request.url?.path == "/api/v2/models" {
        response.body = response.body.replacingOccurrences(
          of: #""selectedModel":"codex-model""#,
          with: #""selectedModel":"\#(choice.withLock { $0 })""#
        )
      }
      return response
    }
    let models = ChatModelStore(
      client: server.client, didFail: { XCTFail("\($0)") })
    defer { models.close() }
    await models.load()
    XCTAssertEqual(models.configuration?.defaultSelection.model, "codex-model")
    try await connect()
    let arrived = expectation(description: "Updated account preference")
    received = { change in if change == .modelPreference { arrived.fulfill() } }
    choice.withLock { $0 = "claude-model" }
    try wire.notify("userPreferenceChanged", channel: wire.memberChannel)
    await fulfillment(of: [arrived], timeout: 3)
    await models.refresh([try XCTUnwrap(changes.last)])
    XCTAssertEqual(models.configuration?.defaultSelection.model, "claude-model")
  }

  func testReturningToTheAppRepairsAFailedWorkspaceSubscription() async throws {
    try await connect()
    let lost = expectation(description: "Unavailable after channel failure")
    offline = lost
    try wire.fail(wire.workspaceChannel)
    await fulfillment(of: [lost], timeout: 3)
    XCTAssertFalse(live.hasContinuousSubscription)
    let repaired = expectation(description: "Member and workspace active again")
    ready = repaired
    wire.attachAutomatically()
    live.setForeground(true)
    await fulfillment(of: [repaired], timeout: 3)
    XCTAssertTrue(live.hasContinuousSubscription)
    XCTAssertEqual(changes, [.initialSubscriptions, .reconnected])
  }

  func testSDKRecoveryTriggersOneCatchUpWithoutForegroundingOrManualRetry() async throws {
    reconnectDelay = 0.1
    try await connect()
    let restored = expectation(description: "Ably restored the transport and channel subscriptions")
    received = { if $0 == .reconnected { restored.fulfill() } }
    wire.attachAutomatically()
    try wire.disconnect()
    await fulfillment(of: [restored], timeout: 3)
    XCTAssertTrue(live.hasContinuousSubscription)
    XCTAssertEqual(changes, [.initialSubscriptions, .reconnected])
  }

  func testManualReconnectRecoversTheThreadListAfterTransportLoss() async throws {
    try await connect()
    let lost = expectation(description: "Transport interrupted")
    offline = lost
    try wire.disconnect()
    await fulfillment(of: [lost], timeout: 3)
    let rejoined = expectation(description: "Chat channels available")
    ready = rejoined
    wire.attachAutomatically()
    live.retry()
    await fulfillment(of: [rejoined], timeout: 3)
    let update = expectation(description: "A new thread arrived after reconnecting")
    received = { if $0 == .threadList { update.fulfill() } }
    try wire.notify("threadListChanged", channel: wire.workspaceChannel)
    await fulfillment(of: [update], timeout: 3)
    XCTAssertEqual(changes, [.initialSubscriptions, .reconnected, .threadList])
    XCTAssertTrue(live.hasContinuousSubscription)
  }
}
/// Observes the next matching presence event on the SDK queue.
private final class ProtocolProbe: Sendable {
  private let next = Mutex<XCTestExpectation?>(nil)

  func expect(_ expectation: XCTestExpectation) {
    next.withLock { $0 = expectation }
  }

  func observe() {
    let expectation = next.withLock { value in
      defer { value = nil }
      return value
    }
    expectation?.fulfill()
  }
}

/// Keep the SDK's authentication, protocol codec, transport and channel state machines.
/// Ably.Private exposes the same socket factory used by ably-cocoa's own transport tests.
private final class FixtureTransport: NSObject, RealtimeTransportFactory, WebSocketFactory,
  ARTHTTPExecutor
{
  let server: RealtimeSocketFixture

  init(server: RealtimeSocketFixture) {
    self.server = server
  }

  func transport(
    withRest rest: ARTRestInternal, options: ARTClientOptions, resumeKey: String?,
    logger: InternalLog
  ) -> ARTRealtimeTransport {
    ARTWebSocketTransport(
      rest: rest, options: options, resumeKey: resumeKey, logger: logger, webSocketFactory: self)
  }

  func createWebSocket(with request: URLRequest, logger: InternalLog?) -> ARTWebSocket {
    FixtureSocket(request: request, server: server)
  }

  func execute(
    _ request: URLRequest, completion callback: ((HTTPURLResponse?, Data?, Error?) -> Void)?
  ) -> (ARTCancellable & NSObjectProtocol)? {
    XCTFail("Unexpected Ably HTTP request: \(fixtureRoute(request))")
    callback?(nil, nil, URLError(.unsupportedURL))
    return nil
  }
}

/// Only the fixture may signal a loss of connectivity.
private final class FixtureReachability: NSObject, ARTReachability {
  init(logger: InternalLog, queue: DispatchQueue) { super.init() }
  func listen(forHost host: String, callback: @escaping (Bool) -> Void) {}
  func off() {}
}

/// The SDK installs its serial delegate queue before open. All delegate calls and state
/// changes run on that queue, including server events originating on the main actor.
private final class FixtureSocket: NSObject, ARTWebSocket, RealtimeSocketPeer, @unchecked Sendable {
  private let request: URLRequest
  private let server: RealtimeSocketFixture
  weak var delegate: ARTWebSocketDelegate?
  var delegateDispatchQueue: DispatchQueue?
  private(set) var readyState: ARTWebSocketReadyState = .connecting

  init(request: URLRequest, server: RealtimeSocketFixture) {
    self.request = request
    self.server = server
  }

  func setDelegateDispatchQueue(_ queue: DispatchQueue) {
    delegateDispatchQueue = queue
  }

  func open() {
    // With a cached token, Ably opens the socket on its own queue during retry().
    // Let that synchronous main-actor call request both reattachments before CONNECTED.
    DispatchQueue.main.async { [weak self] in
      self?.enqueue { socket in
        do {
          try socket.server.open(socket, request: socket.request)
          socket.readyState = .open
          socket.delegate?.webSocketDidOpen?(socket)
        } catch {
          XCTFail("Unexpected Ably socket request: \(fixtureRoute(socket.request)) \(error)")
        }
      }
    }
  }

  func send(_ message: Any?) {
    guard let data = message as? Data else { return XCTFail("Expected an encoded SDK message") }
    do {
      try server.receive(data, from: self)
    } catch {
      XCTFail("Invalid SDK protocol message: \(error)")
    }
  }

  func deliver(_ data: Data) {
    enqueue { socket in
      socket.delegate?.webSocket?(socket, didReceiveMessage: data)
    }
  }

  func goAway() {
    enqueue { socket in
      socket.close(withCode: 1001, reason: nil)
      socket.delegate?.webSocket?(socket, didCloseWithCode: 1001, reason: nil, wasClean: false)
    }
  }

  func close(withCode code: Int, reason: String?) {
    readyState = .closed
    server.close(self)
  }

  private func enqueue(_ operation: @escaping @Sendable (FixtureSocket) -> Void) {
    guard let queue = delegateDispatchQueue else { return XCTFail("Missing Ably delegate queue") }
    queue.async { [weak self] in
      guard let self, readyState != .closed else { return }
      operation(self)
    }
  }
}

/// Include the failed route without printing the SDK's access token from the query.
private func fixtureRoute(_ request: URLRequest) -> String {
  let method = request.httpMethod ?? ""
  guard let url = request.url else { return "\(method) <missing URL>" }
  return "\(method) \(url.scheme ?? "")://\(url.host ?? "")\(url.path)"
}

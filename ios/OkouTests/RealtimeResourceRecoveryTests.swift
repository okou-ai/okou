import Ably.Private
import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RealtimeResourceRecoveryTests: XCTestCase {
  func testDraftEchoDuringSaveReusesTheReceiptButStillReadsTheNextWebEdit() async throws {
    let realtime = makeFixture()
    try await attach(realtime)
    let initial = try liveDraft("Start", revision: 1)
    let first = try liveDraft("First edit", revision: 2)
    let second = try liveDraft("Final edit", revision: 3)
    let saving = DraftRequest(expectation(description: "First autosave"))
    let continuing = DraftRequest(expectation(description: "Autosave of the latest input"))
    let server = DraftServer(
      remote: initial,
      onCommit: { draft, sent in
        XCTAssertFalse(sent)
        if draft.draftUserMessage == first.draftUserMessage {
          XCTAssertEqual(draft.sync, initial.sync)
          await saving.intercept()
          return try draftReceipt(first)
        }
        XCTAssertEqual(draft.draftUserMessage, second.draftUserMessage)
        XCTAssertEqual(draft.sync, first.sync)
        await continuing.intercept()
        return try draftReceipt(second)
      })
    let workspace = server.http.workspace(draftsIn: CacheTestDirectory(owner: self))
    defer {
      realtime.onChange = nil
      saving.release()
      continuing.release()
      await workspace.close().value
    }
    workspace.setPhase(.active)
    workspace.prepareWorkspaceComposer(restoring: .success(nil))
    let composer = workspace.newComposer
    try await waitForBusinessResult(watching: composer) { composer.text == "Start" }
    composer.text = "First edit"
    await fulfillment(of: [saving.sent], timeout: 3)
    let echo = expectation(description: "Ably delivers the commit before its HTTP response")
    realtime.onChange = { change in
      workspace.requestRefresh(change)
      echo.fulfill()
    }
    try realtime.server.notify(
      "draftChanged:new", channel: realtime.memberChannel,
      data: ["epoch": 0, "revision": 2, "signature": try XCTUnwrap(first.sync).signature])
    await fulfillment(of: [echo], timeout: 3)
    composer.text = "Intermediate edit"
    composer.text = "Final edit"
    saving.release()
    await fulfillment(of: [continuing.sent], timeout: 3)
    let path = "/api/chat-drafts/composer"
    XCTAssertEqual(
      server.state.value.withLock { $0.paths }, ["GET " + path, "PUT " + path, "PUT " + path])

    let web = try liveDraft("From Web", revision: 4)
    server.remote = web
    realtime.onChange = { workspace.requestRefresh($0) }
    try realtime.server.notify(
      "draftChanged:new", channel: realtime.memberChannel,
      data: ["epoch": 0, "revision": 4, "signature": try XCTUnwrap(web.sync).signature])
    continuing.release()
    try await waitForBusinessResult(watching: composer) { composer.text == "From Web" }
    XCTAssertEqual(
      server.state.value.withLock { $0.paths },
      ["GET " + path, "PUT " + path, "PUT " + path, "GET " + path])
  }

  func testBrowserActionNotificationRefreshesComputerAccessForTheThread() async throws {
    let realtime = makeFixture()
    try await attach(realtime)
    let threadID = ConversationHistoryFixture.threadID
    let token = "vm0_browser_user_action_" + String(repeating: "A", count: 43)
    let cancelled = Mutex(false)
    let refreshed = expectation(description: "The open card reads the cancellation from the API")
    let browserAction: ChatHTTPFixture.Handler = { request in
      guard matchesChatRequest(request, method: "GET", path: "/api/browser/user-actions/\(token)")
      else { throw URLError(.unsupportedURL) }
      let done = cancelled.withLock { $0 }
      if done { refreshed.fulfill() }
      let completedAt = done ? "\"\(storeDate)\"" : "null"
      return ChatHTTPResponse(
        body: """
          {"requestToken":"\(token)","threadId":"\(threadID)","kind":"input",
          "state":"\(done ? "cancelled" : "pending")","completedAt":\(completedAt),
          "siteOrigin":"https://shop.example.invalid","callbackIds":{
          "success":{"clientEventId":"\(storeEventID(1))","chatThreadSortEventId":"\(storeEventID(2))"},
          "cancellation":{"clientEventId":"\(storeEventID(3))","chatThreadSortEventId":"\(storeEventID(4))"}},
          "fields":[{"key":"city","label":"City","fieldKind":"text","required":true,
          "control":{"tagName":"INPUT","inputType":"text"}}]}
          """)
    }
    let history = ConversationHistoryFixture(count: 0, additional: browserAction)
    let workspace = history.http.workspace()
    defer {
      realtime.onChange = nil
      await workspace.close().value
    }
    await workspace.list.refresh(includingIndicators: false)
    workspace.selectChat(threadID)
    let conversation = try XCTUnwrap(workspace.selectedConversation)
    conversation.approvals.activate()
    let link = try XCTUnwrap(
      ChatBrowserUserActionLink.parse(
        "/browser/actions/\(token)?threadId=\(threadID)&callbackPrompt=Continue",
        webURL: history.http.baseURL, threadID: threadID))
    let card = conversation.approvals.browserUserAction(link)
    guard case .action(let initial) = try await card.stateStore.get(card.lookup).value else {
      return XCTFail("The input request should be available")
    }
    XCTAssertEqual(initial.state, .pending)

    realtime.onChange = { change in
      XCTAssertEqual(change, .computerAccess)
      workspace.requestRefresh(change)
    }
    cancelled.withLock { $0 = true }
    try realtime.server.notify(
      "browserUserActionChanged:\(threadID)", channel: realtime.memberChannel)
    await fulfillment(of: [refreshed], timeout: 3)
    await workspace.resumePendingRefresh()?.value
    guard case .action(let updated) = try await card.stateStore.get(card.lookup).value else {
      return XCTFail("The cancelled request should remain readable")
    }
    XCTAssertEqual(updated.state, .cancelled)
  }

  func testSubscriptionDeadlineAllowsHTTPAndLaterAttachmentReadsTheMissedChange() async throws {
    let deadline = HTTPResponseGate()
    addTeardownBlock { deadline.open() }
    let waiting = expectation(description: "The bounded subscription wait has started")
    let bootstrap = WorkspaceReadBootstrap {
      waiting.fulfill()
      await deadline.wait()
    }
    let fixture = makeFixture(modelBootstrap: bootstrap)
    let startupSwitchRequested = expectFeatureSwitchRequest(fixture)
    let startup = fixture.beginRefresh([.startup])
    await fulfillment(of: [waiting], timeout: 3)
    deadline.open()
    await startup.value
    await fulfillment(of: [startupSwitchRequested], timeout: 3)
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "codex-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 1))

    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    try await attach(fixture)
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 2))
  }

  func testAttachedContinuityGapReadsFreshModelSettings() async throws {
    let fixture = makeFixture()
    await fixture.models.load()
    try await attach(fixture)
    let published = expectation(description: "Settings changed during a channel continuity gap")
    fixture.publication = ("claude-model", published)
    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    let switchRequested = expectFeatureSwitchRequest(fixture)
    try fixture.server.attached(fixture.workspaceChannel)
    await fulfillment(of: [published, switchRequested], timeout: 3)
    await assertRecovered(fixture)
  }

  func testTransportReconnectionRecoversChangesWithoutAnotherNotification() async throws {
    let fixture = makeFixture()
    await fixture.models.load()
    try await attach(fixture)
    let disconnected = expectation(description: "SDK reports the fixture transport is unavailable")
    fixture.unavailable = disconnected
    try fixture.server.disconnect()
    await fulfillment(of: [disconnected], timeout: 3)
    XCTAssertEqual(fixture.sdk?.connection.state, .disconnected)
    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    let published = expectation(description: "Resumed transport reads the missed server change")
    fixture.publication = ("claude-model", published)
    let switchRequested = expectFeatureSwitchRequest(fixture)
    fixture.server.attachAutomatically()
    fixture.service.retry()
    await fulfillment(of: [published, switchRequested], timeout: 3)
    await assertRecovered(fixture)
  }

  func testForegroundAuthorizationFailureWaitsForManualRetryAndReadsMissedChanges() async throws {
    // The fixture's default retry sleep fails the test if a timer is scheduled.
    let fixture = makeFixture()
    await fixture.models.load()
    fixture.service.setForeground(true)
    try await attach(fixture)
    let unavailable = expectation(description: "The failed subscription is reported")
    fixture.unavailable = unavailable
    try fixture.server.fail(fixture.workspaceChannel)
    await fulfillment(of: [unavailable], timeout: 3)

    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    let published = expectation(description: "Retry restores canonical settings")
    fixture.publication = ("claude-model", published)
    let connected = expectation(description: "Both subscriptions recover")
    fixture.connected = connected
    let switchRequested = expectFeatureSwitchRequest(fixture)
    fixture.server.attachAutomatically()
    fixture.service.retry()

    await fulfillment(of: [connected, published, switchRequested], timeout: 3)
    await assertRecovered(fixture)
  }

  func testForegroundConnectionFailureRetriesOnBackoffAndRestoresSubscriptionsAndPresence()
    async throws
  {
    let gates = [HTTPResponseGate(), HTTPResponseGate(), HTTPResponseGate()]
    addTeardownBlock { for gate in gates { gate.open() } }
    let scheduled = (1...3).map { expectation(description: "Automatic retry \($0) is scheduled") }
    let delays = Mutex<[Duration]>([])
    let fixture = makeFixture(retrySleep: { delay in
      let attempt = delays.withLock {
        $0.append(delay)
        return $0.count - 1
      }
      guard attempt < gates.count else { throw CancellationError() }
      scheduled[attempt].fulfill()
      await gates[attempt].wait()
    })
    await fixture.models.load()
    fixture.service.setForeground(true)
    try await attach(fixture)

    // Reconnection keeps failing until the service accepts connections again.
    try fixture.server.failConnections(statusCode: 500)
    await fulfillment(of: [scheduled[0]], timeout: 3)
    gates[0].open()
    await fulfillment(of: [scheduled[1]], timeout: 3)
    gates[1].open()
    await fulfillment(of: [scheduled[2]], timeout: 3)

    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    let published = expectation(description: "Recovered subscriptions read the missed change")
    fixture.publication = ("claude-model", published)
    let connected = expectation(description: "Both subscriptions recover")
    fixture.connected = connected
    let presence = expectation(description: "Foreground presence is entered again")
    fixture.presence.expect(presence)
    let switchRequested = expectFeatureSwitchRequest(fixture)
    fixture.server.acceptConnections()
    fixture.server.attachAutomatically()
    gates[2].open()

    await fulfillment(of: [connected, published, presence, switchRequested], timeout: 3)
    await assertRecovered(fixture)
    XCTAssertEqual(delays.withLock { $0 }, [.seconds(3), .seconds(3), .seconds(6)])
  }

  func testConnectionFailureWhileBackgroundedWaitsForForegroundAndReadsMissedChanges()
    async throws
  {
    // The fixture's default retry sleep fails the test if a timer is scheduled.
    let fixture = makeFixture()
    await fixture.models.load()
    try await attach(fixture)
    let unavailable = expectation(description: "The failed connection is reported")
    fixture.unavailable = unavailable
    try fixture.server.failConnections(statusCode: 500)
    await fulfillment(of: [unavailable], timeout: 3)

    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    let published = expectation(description: "Foreground activation reads the missed change")
    fixture.publication = ("claude-model", published)
    let connected = expectation(description: "Foreground activation restores both subscriptions")
    fixture.connected = connected
    let switchRequested = expectFeatureSwitchRequest(fixture)
    fixture.server.acceptConnections()
    fixture.server.attachAutomatically()
    fixture.service.setForeground(true)

    await fulfillment(of: [connected, published, switchRequested], timeout: 3)
    await assertRecovered(fixture)
  }

  private func assertRecovered(
    _ fixture: RealtimeResourceHarness, file: StaticString = #filePath, line: UInt = #line
  ) async {
    await fixture.drain()
    XCTAssertEqual(
      fixture.models.configuration?.defaultSelection.model, "claude-model", file: file, line: line)
    XCTAssertEqual(
      fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 3), file: file,
      line: line)
  }

  private func makeFixture(
    modelBootstrap: WorkspaceReadBootstrap? = nil,
    retrySleep: @escaping @Sendable (Duration) async throws -> Void = { _ in
      XCTFail("Only a foreground failure without an authorization error retries on a timer")
      throw CancellationError()
    }
  ) -> RealtimeResourceHarness {
    let fixture = RealtimeResourceHarness(modelBootstrap: modelBootstrap, retrySleep: retrySleep)
    addTeardownBlock { @MainActor in await fixture.close() }
    return fixture
  }

  // A model can be published from cached switches before the new switch request reaches HTTP.
  private func expectFeatureSwitchRequest(
    _ fixture: RealtimeResourceHarness, holding response: HTTPResponseGate? = nil
  ) -> XCTestExpectation {
    let requested = expectation(description: "The feature-switch request reaches the HTTP fixture")
    fixture.metadata.nextFeatureSwitchRequest.withLock { handler in
      handler = {
        requested.fulfill()
        await response?.wait()
      }
    }
    return requested
  }

  private func attach(_ fixture: RealtimeResourceHarness) async throws {
    fixture.service.start()
    let result = await XCTWaiter.fulfillment(of: [fixture.attachRequests], timeout: 3)
    _ = try XCTUnwrap(
      result == .completed ? true : nil, "Missing workspace or member ATTACH: \(result)")
    let connected = expectation(description: "Both durable subscriptions are connected")
    let switchRequested = expectFeatureSwitchRequest(fixture)
    fixture.connected = connected
    try fixture.server.attached(fixture.workspaceChannel)
    try fixture.server.attached(fixture.memberChannel)
    await fulfillment(of: [connected, switchRequested], timeout: 3)
    await fixture.drain()
  }
}

@MainActor
private final class RealtimeResourceHarness {
  let server: RealtimeSocketFixture
  let attachRequests = XCTestExpectation(description: "Workspace and member ATTACH on one socket")
  let models: ChatModelStore
  let http: ChatHTTPFixture
  let metadata: RealtimeMetadataFixture
  /// Foreground presence messages published by the SDK.
  let presence = ProtocolProbe()
  private let resources: WorkspaceResources
  private let modelBootstrap: WorkspaceReadBootstrap?
  private let retrySleep: @Sendable (Duration) async throws -> Void
  let userID: String
  let workspaceID: String
  var workspaceChannel: String { server.workspaceChannel }
  var memberChannel: String { server.memberChannel }
  private var tasks: [Task<Void, Never>] = []
  var sdk: ARTRealtime?
  var connected: XCTestExpectation?
  var unavailable: XCTestExpectation?
  var publication: (String, XCTestExpectation)?
  var onChange: ((ChatInvalidation) -> Void)?

  lazy var service = RealtimeService(
    userID: userID, workspaceID: workspaceID,
    tokenProvider: { "fixture.jwt.token" },
    onChange: { [weak self] change in
      guard let self else { return }
      onChange?(change)
      if change == .realtimeResume || change == .realtimeGap {
        modelBootstrap?.beginRecovery()
      }
      tasks.append(
        Task { @MainActor [self] in
          await models.refresh([change])
          if let (model, expectation) = publication,
            models.configuration?.defaultSelection.model == model
          {
            publication = nil
            expectation.fulfill()
          }
        })
    },
    onConnection: { [weak self] status in
      guard let self else { return }
      modelBootstrap?.connectionChanged(status)
      if status == .connected {
        let expectation = connected
        connected = nil
        expectation?.fulfill()
      } else if status == .unavailable {
        let expectation = unavailable
        unavailable = nil
        expectation?.fulfill()
      }
    },
    createRealtime: { [unowned self] options in
      let transport = FixtureTransport(server: server)
      options.testOptions.transportFactory = transport
      options.testOptions.httpExecutor = transport
      options.testOptions.reachabilityClass = FixtureReachability.self
      options.testOptions.disableLocalDevice = true
      options.realtimeHost = "realtime.invalid"
      options.restHost = "rest.invalid"
      options.useBinaryProtocol = false
      options.fallbackHosts = []
      // The test explicitly reconnects through the public SDK API.
      options.disconnectedRetryTimeout = 60
      let realtime = ARTRealtime(options: options)
      sdk = realtime
      return realtime
    }, retrySleep: retrySleep)

  init(
    modelBootstrap: WorkspaceReadBootstrap?,
    retrySleep: @escaping @Sendable (Duration) async throws -> Void
  ) {
    self.modelBootstrap = modelBootstrap
    self.retrySleep = retrySleep
    let userID = "realtime-user-\(UUID().uuidString)"
    self.userID = userID
    workspaceID = "realtime-workspace-\(UUID().uuidString)"
    let metadata = RealtimeMetadataFixture()
    self.metadata = metadata
    http = ChatHTTPFixture(
      onUnhandledRequest: { XCTFail($0) },
      handler: { request in
        guard var result = ModelHTTPFixtures.authenticatedWorkspaceRead(request) else {
          throw URLError(.unsupportedURL)
        }
        let path = request.url!.path
        metadata.requests.withLock { $0[path, default: 0] += 1 }
        if path == "/api/feature-switches/enabled" {
          let onRequest = metadata.nextFeatureSwitchRequest.withLock { handler in
            defer { handler = nil }
            return handler
          }
          await onRequest?()
        } else if path == "/api/v2/models" {
          result.body = result.body.replacingOccurrences(
            of: "\"selectedModel\":\"codex-model\"",
            with: "\"selectedModel\":\"\(metadata.remoteModel.withLock { $0 })\"")
        }
        return result
      })
    let resources = WorkspaceResources(
      client: http.client, sync: ChatSync(client: http.client),
      sleep: { try await Task.sleep(for: $0) }, modelBootstrap: modelBootstrap)
    self.resources = resources
    models = ChatModelStore(
      client: http.client, webURL: http.baseURL, resources: resources,
      didFail: { XCTFail("\($0)") })
    server = RealtimeSocketFixture(
      clientID: userID, workspaceID: workspaceID,
      onSubscriptions: { [attachRequests] in attachRequests.fulfill() },
      onPresenceEnter: { [presence] in presence.observe() })
  }

  func beginRefresh(_ changes: Set<ChatInvalidation>) -> Task<Void, Never> {
    let task = Task.immediate { await models.refresh(changes) }
    tasks.append(task)
    return task
  }

  func drain() async {
    while !tasks.isEmpty {
      let pending = tasks
      tasks.removeAll()
      for task in pending { await task.value }
    }
  }

  func close() async {
    service.stop()
    models.close()
    resources.close()
    await drain()
    server.stop()
    sdk = nil
  }

  func expectedRequests(rounds: Int) -> [String: Int] {
    ["/api/v2/models": rounds, "/api/feature-switches/enabled": rounds]
  }
}

private final class RealtimeMetadataFixture: Sendable {
  let requests = Mutex<[String: Int]>([:])
  let remoteModel = Mutex("codex-model")
  let nextFeatureSwitchRequest = Mutex<(@Sendable () async -> Void)?>(nil)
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

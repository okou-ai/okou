import Ably
import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RealtimeResourceRecoveryTests: XCTestCase {
  func testBrowserActionNotificationRefreshesComputerAccessForTheThread() async throws {
    let realtime = try await makeFixture()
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
    let fixture = try await makeFixture(modelBootstrap: bootstrap)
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
    let fixture = try await makeFixture()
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
    let fixture = try await makeFixture()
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
    let fixture = try await makeFixture()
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
    let fixture = try await makeFixture(retrySleep: { delay in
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
    let fixture = try await makeFixture()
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
  ) async throws -> RealtimeResourceHarness {
    let fixture = try RealtimeResourceHarness(
      owner: self, modelBootstrap: modelBootstrap, retrySleep: retrySleep)
    addTeardownBlock { @MainActor in
      await fixture.close()
      XCTAssertEqual(fixture.server.errors, [])
    }
    try await fixture.prepare()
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
    let connected = expectation(description: "Both durable subscriptions are connected")
    let switchRequested = expectFeatureSwitchRequest(fixture)
    fixture.connected = connected
    fixture.service.start()
    await fulfillment(of: [fixture.attachRequests], timeout: 3)
    try fixture.server.attached(fixture.workspaceChannel)
    try fixture.server.attached(fixture.memberChannel)
    await fulfillment(of: [connected, switchRequested], timeout: 3)
    await fixture.drain()
  }
}

@MainActor
private final class RealtimeResourceHarness {
  let server: RealtimeHTTPFixture
  let attachRequests: XCTestExpectation
  let models: ChatModelStore
  let http: ChatHTTPFixture
  let metadata: RealtimeMetadataFixture
  /// Foreground presence messages the SDK publishes to loopback.
  let presence = ProtocolProbe()
  private let resources: WorkspaceResources
  private let modelBootstrap: WorkspaceReadBootstrap?
  private let retrySleep: @Sendable (Duration) async throws -> Void
  let userID: String
  let workspaceID: String
  var workspaceChannel: String { "user-org:\(userID):\(workspaceID)" }
  var memberChannel: String { "user-org:\(userID):\(workspaceID):member" }
  private var port: UInt16 = 0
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
      options.realtimeHost = "127.0.0.1"
      options.restHost = "127.0.0.1"
      options.port = Int(port)
      options.tls = false
      options.useBinaryProtocol = false
      options.fallbackHosts = []
      // The test explicitly reconnects through the public SDK API.
      options.disconnectedRetryTimeout = 60
      let realtime = ARTRealtime(options: options)
      sdk = realtime
      return realtime
    }, retrySleep: retrySleep)

  init(
    owner: XCTestCase, modelBootstrap: WorkspaceReadBootstrap?,
    retrySleep: @escaping @Sendable (Duration) async throws -> Void
  ) throws {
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
    let attachRequests = owner.expectation(
      description: "Both SDK channel attach requests reach loopback")
    attachRequests.expectedFulfillmentCount = 2
    self.attachRequests = attachRequests
    let count = Mutex(0)
    let presence = presence
    let foregroundChannel = "user-org-foreground:\(userID):\(workspaceID)"
    server = try RealtimeHTTPFixture(
      clientID: userID,
      onPresenceEnter: { channel in
        if channel == foregroundChannel { presence.observe() }
      },
      onProtocol: { action, channel in
        guard action == 10, !channel.hasPrefix("user-org-foreground:") else { return }
        let total = count.withLock {
          $0 += 1
          return $0
        }
        if total <= 2 { attachRequests.fulfill() }
      })
  }

  func prepare() async throws { port = try await server.start() }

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

/// Fulfills one expectation with the next protocol message loopback receives off the main actor.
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

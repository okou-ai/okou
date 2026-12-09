import Ably
import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class RealtimeResourceRecoveryTests: XCTestCase {
  func testCoordinatedStartupReadsOnceAfterSubscriptionsAndStillRecoversAContinuityGap()
    async throws
  {
    let deadline = ModelResponseGate()
    addTeardownBlock { deadline.open() }
    let waiting = expectation(description: "Model consumers are waiting for initial subscriptions")
    let bootstrap = WorkspaceReadBootstrap {
      waiting.fulfill()
      await deadline.wait()
    }
    let fixture = try await makeFixture(modelBootstrap: bootstrap)
    let startup = fixture.beginRefresh([.startup])
    await fulfillment(of: [waiting], timeout: 3)
    let changedWhileWaiting = fixture.beginRefresh([.modelPreference])
    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }

    try await attach(fixture)
    await startup.value
    await changedWhileWaiting.value
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 1))

    let switchResponse = ModelResponseGate()
    defer { switchResponse.open() }
    let switchRequested = expectFeatureSwitchRequest(fixture, holding: switchResponse)
    fixture.metadata.remoteModel.withLock { $0 = "codex-model" }
    let published = expectation(description: "A later continuity gap still revalidates models")
    fixture.publication = ("codex-model", published)
    try fixture.server.attached(fixture.workspaceChannel)
    await fulfillment(of: [published, switchRequested], timeout: 3)
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "codex-model")
    // Release the response before draining, including when publication timed out.
    switchResponse.open()
    await fixture.drain()
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 2))
  }

  func testSubscriptionDeadlineAllowsHTTPAndLaterAttachmentReadsTheMissedChange() async throws {
    let deadline = ModelResponseGate()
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

  func testInitialSubscriptionsCatchUpOnceAndReadChangesMissedBeforeAttachment() async throws {
    let fixture = try await makeFixture()
    await fixture.models.load()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "codex-model")
    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    try await attach(fixture)
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    let requests = fixture.metadata.requests.withLock { $0 }
    XCTAssertEqual(requests, fixture.expectedRequests(rounds: 2))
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
    await fixture.drain()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 3))
  }

  func testFailedChannelDoesNotStrandCatchupForTheOtherSubscription() async throws {
    let fixture = try await makeFixture()
    await fixture.models.load()
    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    let published = expectation(description: "Settings recover despite a failed subscription")
    fixture.publication = ("claude-model", published)
    fixture.service.start()
    await fulfillment(of: [fixture.attachRequests], timeout: 3)
    try fixture.server.fail(fixture.workspaceChannel)
    await fulfillment(of: [published], timeout: 3)
    await fixture.drain()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    try fixture.server.attached(fixture.userChannel)
  }

  func testSingleChannelReattachmentReadsChangesMadeWhileDetached() async throws {
    let fixture = try await makeFixture()
    await fixture.models.load()
    try await attach(fixture)
    let channel = try XCTUnwrap(fixture.sdk).channels.get(fixture.workspaceChannel)
    let detached = expectation(description: "The SDK confirms this channel is detached")
    channel.once(.detached) { _ in detached.fulfill() }
    channel.detach()
    await fulfillment(of: [detached], timeout: 3)
    fixture.metadata.remoteModel.withLock { $0 = "claude-model" }
    let published = expectation(description: "Reattached subscription publishes canonical settings")
    fixture.publication = ("claude-model", published)
    let switchRequested = expectFeatureSwitchRequest(fixture)
    fixture.server.attachAutomatically()
    channel.attach()
    await fulfillment(of: [published, switchRequested], timeout: 3)
    await fixture.drain()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 3))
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
    await fixture.drain()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 3))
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
    await fixture.drain()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 3))
  }

  func testForegroundConnectionFailureRetriesOnBackoffAndRestoresSubscriptionsAndPresence()
    async throws
  {
    let gates = [ModelResponseGate(), ModelResponseGate(), ModelResponseGate()]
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
    await fixture.drain()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 3))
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
    await fixture.drain()
    XCTAssertEqual(fixture.models.configuration?.defaultSelection.model, "claude-model")
    XCTAssertEqual(fixture.metadata.requests.withLock { $0 }, fixture.expectedRequests(rounds: 3))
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
    _ fixture: RealtimeResourceHarness, holding response: ModelResponseGate? = nil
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
    try fixture.server.attached(fixture.userChannel)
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
  var userChannel: String { "user:\(userID)" }
  private var port: UInt16 = 0
  private var tasks: [Task<Void, Never>] = []
  var sdk: ARTRealtime?
  var connected: XCTestExpectation?
  var unavailable: XCTestExpectation?
  var publication: (String, XCTestExpectation)?

  lazy var service = RealtimeService(
    userID: userID, workspaceID: workspaceID,
    tokenProvider: { "fixture.jwt.token" },
    onChange: { [weak self] change in
      guard let self else { return }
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
        guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
        let path = request.url!.path
        metadata.requests.withLock { $0[path, default: 0] += 1 }
        var result = try ModelHTTPFixtures.response(request)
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

@MainActor
final class WorkspaceModelRecoveryTests: XCTestCase {
  func testForegroundAndTransportRecoveryReadOneModelBaseline() async throws {
    let initialDeadline = ModelResponseGate()
    let recoveryDeadline = ModelResponseGate()
    let recovering = Mutex(false)
    let waiting = expectation(description: "Recovery model reads await subscriptions")
    let bootstrap = WorkspaceReadBootstrap {
      if recovering.withLock({ $0 }) {
        waiting.fulfill()
        await recoveryDeadline.wait()
      } else {
        await initialDeadline.wait()
      }
    }
    let fixture = try ModelRecoveryFixture(bootstrap: bootstrap)
    addTeardownBlock {
      initialDeadline.open()
      recoveryDeadline.open()
      await fixture.close()
    }
    try await fixture.start()
    let disconnected = expectation(description: "Transport is disconnected")
    fixture.workspace.setPhase(.background)
    try fixture.realtime.disconnectTransport(observed: disconnected)
    await fulfillment(of: [disconnected], timeout: 3)
    recovering.withLock { $0 = true }
    fixture.http.setRemoteModel("claude-model")

    // Foreground activation reconnects at once; loopback refuses it until the reader waits.
    let refused = expectation(description: "The foreground reconnection was refused")
    try fixture.realtime.expectRetryTimer(refused)
    let switchRequested = fixture.http.expectFeatureSwitchRequest(in: self)
    fixture.workspace.setPhase(.active)
    let refresh = try XCTUnwrap(fixture.workspace.resumePendingRefresh())
    await fulfillment(of: [waiting, refused], timeout: 3)
    try fixture.realtime.reconnectTransport()
    await refresh.value

    XCTAssertEqual(fixture.workspace.newModelSelection.selection.model, "claude-model")
    XCTAssertTrue(fixture.workspace.newModelSelection.canSend)
    await fulfillment(of: [switchRequested], timeout: 3)
    XCTAssertEqual(fixture.http.modelRequests, fixture.http.expectedModelRequests(rounds: 2))
  }

  func testEarlyHTTPReadRevalidatesAChangeMissedBeforeTransportRecovery() async throws {
    let initialDeadline = ModelResponseGate()
    let recoveryDeadline = ModelResponseGate()
    let recovering = Mutex(false)
    let waiting = expectation(description: "Recovery's bounded wait has started")
    let bootstrap = WorkspaceReadBootstrap {
      if recovering.withLock({ $0 }) {
        waiting.fulfill()
        await recoveryDeadline.wait()
      } else {
        await initialDeadline.wait()
      }
    }
    let fixture = try ModelRecoveryFixture(bootstrap: bootstrap)
    addTeardownBlock {
      initialDeadline.open()
      recoveryDeadline.open()
      await fixture.close()
    }
    try await fixture.start()
    let disconnected = expectation(description: "Transport is unavailable")
    fixture.workspace.setPhase(.background)
    try fixture.realtime.disconnectTransport(observed: disconnected)
    await fulfillment(of: [disconnected], timeout: 3)
    recovering.withLock { $0 = true }
    let refused = expectation(description: "The foreground reconnection was refused")
    try fixture.realtime.expectRetryTimer(refused)
    let fallbackSwitchRequested = fixture.http.expectFeatureSwitchRequest(in: self)
    fixture.workspace.setPhase(.active)
    let refresh = try XCTUnwrap(fixture.workspace.resumePendingRefresh())
    await fulfillment(of: [waiting, refused], timeout: 3)
    recoveryDeadline.open()
    await refresh.value
    XCTAssertEqual(fixture.workspace.newModelSelection.selection.model, "codex-model")
    await fulfillment(of: [fallbackSwitchRequested], timeout: 3)
    XCTAssertEqual(fixture.http.modelRequests, fixture.http.expectedModelRequests(rounds: 2))

    fixture.http.setRemoteModel("claude-model")
    let catchUpSwitchRequested = fixture.http.expectFeatureSwitchRequest(in: self)
    try fixture.realtime.reconnectTransport()
    try await waitForBusinessResult(watching: fixture.workspace.newModelSelection) {
      fixture.workspace.newModelSelection.selection.model == "claude-model"
    }

    await fulfillment(of: [catchUpSwitchRequested], timeout: 3)
    XCTAssertEqual(fixture.http.modelRequests, fixture.http.expectedModelRequests(rounds: 3))
  }

  func testForegroundWithHealthySubscriptionsRevalidatesOnce() async throws {
    let fixture = try ModelRecoveryFixture(bootstrap: WorkspaceReadBootstrap())
    addTeardownBlock { await fixture.close() }
    try await fixture.start()
    await fixture.workspace.resumePendingRefresh()?.value
    let listReads = fixture.http.history.requests.values.withLock {
      $0.filter { $0 == "GET /api/chat-threads/events" }.count
    }
    XCTAssertEqual(listReads, 1)
    fixture.workspace.setPhase(.background)
    fixture.http.setRemoteModel("claude-model")

    let switchRequested = fixture.http.expectFeatureSwitchRequest(in: self)
    fixture.workspace.setPhase(.active)
    await fixture.workspace.resumePendingRefresh()?.value

    XCTAssertEqual(fixture.workspace.newModelSelection.selection.model, "claude-model")
    XCTAssertTrue(fixture.workspace.newModelSelection.canSend)
    await fulfillment(of: [switchRequested], timeout: 3)
    XCTAssertEqual(fixture.http.modelRequests, fixture.http.expectedModelRequests(rounds: 2))
    XCTAssertEqual(
      fixture.http.history.requests.values.withLock {
        $0.filter { $0 == "GET /api/chat-threads/events" }.count
      }, listReads)
  }

  func testResumedChannelPreservesTheBaselineAndStillAppliesPreferenceNotifications() async throws {
    let deadline = ModelResponseGate()
    let registered = expectation(description: "The workspace channel is registered for injection")
    let fixture = try ModelRecoveryFixture(
      bootstrap: WorkspaceReadBootstrap { await deadline.wait() },
      onChannelAttach: { registered.fulfill() })
    addTeardownBlock {
      deadline.open()
      await fixture.close()
    }
    try await fixture.start()
    await fulfillment(of: [registered], timeout: 3)
    fixture.http.setRemoteModel("claude-model")

    try fixture.server.attached(fixture.channel, resumed: true)
    try fixture.server.notify("userPreferenceChanged", channel: fixture.channel)
    try await waitForBusinessResult(watching: fixture.workspace.newModelSelection) {
      fixture.workspace.newModelSelection.selection.model == "claude-model"
    }

    var expected = fixture.http.expectedModelRequests(rounds: 1)
    expected["/api/v2/models"] = 2
    XCTAssertEqual(fixture.http.modelRequests, expected)
  }
}

@MainActor
final class ModelRecoveryFixture {
  let realtime: LoopbackRealtimeFixture
  var server: RealtimeHTTPFixture { realtime.server }
  let http: WorkspaceStartupFixture
  private let bootstrap: WorkspaceReadBootstrap
  private let indicatorsBootstrap: WorkspaceReadBootstrap?
  private let userID = "recovery-user-\(UUID().uuidString)"
  private let workspaceID = "recovery-workspace-\(UUID().uuidString)"
  var channel: String { "user-org:\(userID):\(workspaceID)" }
  var indicatorReads: Int {
    http.history.requests.values.withLock { $0.filter { $0 == "GET /api/indicators" }.count }
  }

  lazy var workspace = http.workspace(
    modelBootstrap: bootstrap, indicatorsBootstrap: indicatorsBootstrap,
    createRealtime: realtime.factory)

  init(
    bootstrap: WorkspaceReadBootstrap,
    indicatorsBootstrap: WorkspaceReadBootstrap? = nil,
    beforeRealtimeToken: (@Sendable () async throws -> Void)? = nil,
    onChannelAttach: @escaping @Sendable () -> Void = {},
    indicators: ChatHTTPFixture.Handler? = nil
  ) throws {
    self.bootstrap = bootstrap
    self.indicatorsBootstrap = indicatorsBootstrap
    let expectedChannel = "user-org:\(userID):\(workspaceID)"
    realtime = try LoopbackRealtimeFixture(clientID: userID) { action, channel in
      guard action == 10, channel == expectedChannel else { return }
      onChannelAttach()
    }
    http = WorkspaceStartupFixture(
      beforeRealtimeToken: beforeRealtimeToken,
      realtimeToken: #"{"token":"fixture.jwt.token"}"#, indicators: indicators)
  }

  func start(loadModels: Bool = true) async throws {
    try await realtime.start()
    server.attachAutomatically()
    workspace.setPhase(.active)
    guard loadModels else {
      await workspace.start(userID: userID, workspaceID: workspaceID)
      return
    }
    async let models: Void = workspace.newModelSelection.open()
    await workspace.start(userID: userID, workspaceID: workspaceID)
    await models
    XCTAssertEqual(workspace.newModelSelection.selection.model, "codex-model")
    XCTAssertEqual(http.modelRequests, http.expectedModelRequests(rounds: 1))
  }

  func close() async {
    await workspace.close().value
    realtime.stop()
  }
}

/// Owns SDK configuration and lifetime for workspace tests using the real loopback provider.
@MainActor
final class LoopbackRealtimeFixture {
  let server: RealtimeHTTPFixture
  private var port: UInt16 = 0
  private(set) var sdk: ARTRealtime?

  var factory: RealtimeService.ClientFactory {
    { [unowned self] options in
      options.realtimeHost = "127.0.0.1"
      options.restHost = "127.0.0.1"
      options.port = Int(port)
      options.tls = false
      options.useBinaryProtocol = false
      options.fallbackHosts = []
      options.disconnectedRetryTimeout = 60
      let realtime = ARTRealtime(options: options)
      sdk = realtime
      return realtime
    }
  }

  init(
    clientID: String, onProtocol: @escaping @Sendable (Int, String) -> Void = { _, _ in }
  ) throws {
    server = try RealtimeHTTPFixture(clientID: clientID, onProtocol: onProtocol)
  }

  func start() async throws { port = try await server.start() }

  /// Drops the transport and refuses new ones until `reconnectTransport()`. `observed` is
  /// fulfilled once the SDK waits for its retry timer.
  func disconnectTransport(observed: XCTestExpectation) throws {
    let connection = try XCTUnwrap(sdk).connection
    server.refuseConnections()
    awaitRetryTimer(connection, observed)
    try server.disconnect()
  }

  /// Fulfills `observed` the next time the SDK waits for its retry timer, when no attempt is in
  /// flight and `connect()` starts a new one.
  func expectRetryTimer(_ observed: XCTestExpectation) throws {
    awaitRetryTimer(try XCTUnwrap(sdk).connection, observed)
  }

  func reconnectTransport() throws {
    server.acceptConnections()
    try XCTUnwrap(sdk).connect()
  }

  private func awaitRetryTimer(_ connection: ARTConnection, _ observed: XCTestExpectation) {
    connection.once(.disconnected) { [weak self] change in
      // Losing a connected transport first retries at once, without a timer.
      if change.retryIn > 1 {
        observed.fulfill()
      } else {
        self?.awaitRetryTimer(connection, observed)
      }
    }
  }

  func detach(_ channel: String) throws {
    try XCTUnwrap(sdk).channels.get(channel).detach()
  }

  func attach(_ channel: String) throws {
    try XCTUnwrap(sdk).channels.get(channel).attach()
  }

  func stop() {
    server.stop()
    sdk = nil
    XCTAssertEqual(server.errors, [])
  }
}

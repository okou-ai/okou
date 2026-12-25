import Foundation
import XCTest

@testable import OkouCore

/// Stands in for the `okou-node desktop` child process; shared with `HostLifecycleTests`.
final class FakeNodeProcess: NodeProcessHandle, @unchecked Sendable {
  private let lock = NSLock()
  private var lines: [JSONValue] = []
  private var rejectPrepare = false
  private var inputClosed = false
  private var terminated = false
  private let onOutputLine: @Sendable (Data) -> Void
  private let onExit: @Sendable () -> Void
  private var onWrite: (@Sendable (JSONValue, FakeNodeProcess) -> Void)?

  init(
    onOutputLine: @escaping @Sendable (Data) -> Void,
    onExit: @escaping @Sendable () -> Void,
    onWrite: (@Sendable (JSONValue, FakeNodeProcess) -> Void)? = nil
  ) {
    self.onOutputLine = onOutputLine
    self.onExit = onExit
    self.onWrite = onWrite
  }

  func rejectUpdateRequest() {
    lock.withLock { rejectPrepare = true }
  }

  func write(_ data: Data) throws {
    let value = try JSONDecoder().decode(JSONValue.self, from: data)
    if value["type"].string == "prepareUpdate", lock.withLock({ rejectPrepare }) {
      throw CocoaError(.fileWriteUnknown)
    }
    let writeHandler = lock.withLock {
      lines.append(value)
      return onWrite
    }
    writeHandler?(value, self)
  }

  func closeInput() {
    lock.withLock { inputClosed = true }
    onExit()
  }

  func terminate() {
    lock.withLock { terminated = true }
    onExit()
  }

  func ready() {
    onOutputLine(
      Data(
        #"{"type":"ready","tunnelV3Version":3,"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#
          .utf8))
  }

  func output(_ line: String) {
    onOutputLine(Data(line.utf8))
  }

  func updateReady() {
    onOutputLine(Data(#"{"type":"updateReady"}"#.utf8))
  }

  func crash() {
    onExit()
  }

  var messages: [JSONValue] { lock.withLock { lines } }
  var messageTypes: [String] { messages.compactMap { $0["type"].string } }
  var didCloseInput: Bool { lock.withLock { inputClosed } }
}

final class NodeLaunchRecorder: @unchecked Sendable {
  private let lock = NSLock()
  private var launched: [FakeNodeProcess] = []
  private let automaticallyReady: Bool
  private let onWrite: (@Sendable (JSONValue, FakeNodeProcess) -> Void)?

  init(
    automaticallyReady: Bool = true,
    onWrite: (@Sendable (JSONValue, FakeNodeProcess) -> Void)? = nil
  ) {
    self.automaticallyReady = automaticallyReady
    self.onWrite = onWrite
  }

  func launch(
    onOutputLine: @escaping @Sendable (Data) -> Void,
    onExit: @escaping @Sendable () -> Void
  ) -> FakeNodeProcess {
    let process = FakeNodeProcess(
      onOutputLine: onOutputLine, onExit: onExit, onWrite: onWrite)
    lock.withLock { launched.append(process) }
    if automaticallyReady { process.ready() }
    return process
  }

  var processes: [FakeNodeProcess] { lock.withLock { launched } }
}

final class NodeProcessManagerTests: XCTestCase {
  private let fastRestart = NodeRestartPolicy(
    initialDelay: .milliseconds(10), maximumDelay: .milliseconds(40), stableUptime: .seconds(60))

  private func makeManager(_ recorder: NodeLaunchRecorder) -> NodeProcessManager {
    NodeProcessManager(
      launcher: { onOutputLine, onExit in
        recorder.launch(onOutputLine: onOutputLine, onExit: onExit)
      },
      restartPolicy: fastRestart)
  }

  private func waitUntil(
    timeout: Duration = .seconds(2), _ condition: @escaping () async -> Bool
  ) async {
    var waited: Duration = .zero
    while !(await condition()), waited < timeout {
      try? await Task.sleep(for: .milliseconds(10))
      waited += .milliseconds(10)
    }
  }

  func testBackgroundUpdateWaitsForNodeBeforeStopping() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    let update = Task {
      if await manager.waitForUpdateWindow() { await manager.stop() }
    }
    await waitUntil { node.messageTypes.contains("prepareUpdate") }
    XCTAssertEqual(node.messageTypes.last, "prepareUpdate")
    XCTAssertFalse(node.didCloseInput)
    node.updateReady()
    await update.value
    XCTAssertTrue(node.didCloseInput)
  }

  func testFailedPrepareCannotAuthorizeBackgroundUpdate() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    node.rejectUpdateRequest()
    let ready = await manager.waitForUpdateWindow()
    XCTAssertFalse(ready)
    XCTAssertFalse(node.didCloseInput)
    await manager.stop()
  }

  func testControlMessageEncodingMatchesNodeContract() throws {
    let configure = NodeControlMessage.configure(
      hostId: "00000000-0000-0000-0000-000000000001",
      workspaces: ["ws-b": "/Users/test/b", "ws-a": "/Users/test/a"],
      permissions: .object([
        "accessibility": .bool(true), "screenRecording": .bool(false),
        "automation": .object([:]),
      ])
    ).line
    XCTAssertEqual(configure.last, 0x0A)
    XCTAssertEqual(
      String(decoding: configure.dropLast(), as: UTF8.self),
      #"{"hostId":"00000000-0000-0000-0000-000000000001","permissions":{"accessibility":true,"screenRecording":false},"type":"configure","workspaces":[{"id":"ws-a","path":"/Users/test/a"},{"id":"ws-b","path":"/Users/test/b"}]}"#
    )

    XCTAssertEqual(
      String(decoding: NodeControlMessage.accessRevoked.line, as: UTF8.self),
      "{\"type\":\"accessRevoked\"}\n")
    XCTAssertEqual(
      String(decoding: NodeControlMessage.refreshLocalAgentHooks.line, as: UTF8.self),
      "{\"type\":\"refreshLocalAgentHooks\"}\n")
    XCTAssertEqual(
      String(decoding: NodeControlMessage.goaway(reason: "shutdown").line, as: UTF8.self),
      "{\"reason\":\"shutdown\",\"type\":\"goaway\"}\n")
  }

  func testLocalAgentHooksHealthClassifiesDetectedAndPendingHarnesses() throws {
    let none = try JSONDecoder().decode(
      LocalAgentHooksHealth.self,
      from: Data(#"{"claude":"cli_not_found","codex":"cli_not_found","antigravity":"cli_not_found"}"#.utf8))
    XCTAssertFalse(none.hasDetectedTools)
    XCTAssertFalse(none.allReady)
    XCTAssertFalse(none.anyReady)

    let outdated = try JSONDecoder().decode(
      LocalAgentHooksHealth.self,
      from: Data(#"{"claude":"ready","codex":"outdated","antigravity":"cli_not_found"}"#.utf8))
    XCTAssertTrue(outdated.hasDetectedTools)
    XCTAssertFalse(outdated.allReady)
    XCTAssertTrue(outdated.anyReady)
    XCTAssertTrue(outdated.needsUpdate)
    XCTAssertEqual(outdated.detectedNames, ["Claude Code", "Codex"])
    XCTAssertEqual(outdated.pendingNames, ["Codex"])

    let installResult = try JSONDecoder().decode(
      LocalAgentHooksInstallResult.self,
      from: Data(
        #"{"health":{"claude":"ready","codex":"ready","antigravity":"cli_not_found"},"codexNeedsManualTrust":true}"#
          .utf8))
    XCTAssertTrue(installResult.health.allReady)
    XCTAssertTrue(installResult.codexNeedsManualTrust)
  }

  func testRefreshLocalAgentHooksSendsControlMessageWhenReady() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    await manager.refreshLocalAgentHooks()
    XCTAssertTrue(node.messageTypes.contains("refreshLocalAgentHooks"))
    await manager.stop()
  }

  func testReadyLineParsing() {
    XCTAssertFalse(
      NodeControlMessage.isReady(
        Data(#"{"type":"ready","tunnelV3Version":1}"#.utf8)))
    XCTAssertTrue(
      NodeControlMessage.isReady(
        Data(#"{"type":"ready","tunnelV3Version":3}"#.utf8)))
    XCTAssertFalse(NodeControlMessage.isReady(Data("not json".utf8)))
  }

  func testRestartBackoffDoublesUpToMaximum() {
    let policy = NodeRestartPolicy()
    XCTAssertEqual(policy.delay(attempt: 1), .milliseconds(500))
    XCTAssertEqual(policy.delay(attempt: 2), .seconds(1))
    XCTAssertEqual(policy.delay(attempt: 4), .seconds(4))
    XCTAssertEqual(policy.delay(attempt: 7), .seconds(30))
    XCTAssertEqual(policy.delay(attempt: 100), .seconds(30))
  }

  func testLineBufferSplitsChunkedOutput() {
    let received = LockedLines()
    let buffer = LineBuffer { received.append($0) }
    buffer.append(Data(#"{"type":"re"#.utf8))
    buffer.append(Data("ady\"}\nsecond\nthi".utf8))
    XCTAssertEqual(received.values, [#"{"type":"ready"}"#, "second"])
  }

  private func chromeRegistration() throws -> ChromeRegistration {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    addTeardownBlock { try? FileManager.default.removeItem(at: root) }
    return try XCTUnwrap(ChromeRegistration(
      extensionID: "hhgdkphkgelbkkpkmhipademihjdgfcd", development: true,
      helper: URL(fileURLWithPath: "/bin/sh"), support: root))
  }

  func testChromeRequiresPermissionsAndAnAcknowledgedBundledHost() async throws {
    let resumed = expectation(description: "Chrome reopens after the stop acknowledgement")
    let recorder = NodeLaunchRecorder { message, node in
      if message["type"].string == "chrome", message["extension"].string != nil,
        node.messages.contains(where: { $0["type"].string == "chrome" && $0["extension"] == .null })
      {
        resumed.fulfill()
      }
    }
    let manager = NodeProcessManager(launcher: recorder.launch)
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    let registration = try chromeRegistration()
    let id = registration.extensionID
    let profile = UUID().uuidString
    let connected = expectation(description: "Profile connected")
    let renamed = expectation(description: "Same profile renamed and idle")
    let cleared = expectation(description: "Permission loss cleared the profile")
    let restored = expectation(description: "Profile restored after duplicate stop events")
    let detached = expectation(description: "Host replacement cleared the restored profile")
    let closed = expectation(description: "The previous host's stream ended")
    let stream = await manager.configureChrome(registration)
    let updates = try XCTUnwrap(stream)
    let observation = Task {
      let sequence: [(String?, Int?, XCTestExpectation)] = [
        ("Work", 1, connected), ("Personal", 0, renamed), (nil, nil, cleared),
        ("Restored", 0, restored), (nil, nil, detached),
      ]
      var expected = sequence.makeIterator()
      for await update in updates {
        guard let (name, active, event) = expected.next() else {
          XCTFail("Unexpected Chrome update after host replacement")
          break
        }
        XCTAssertNil(update.notice)
        XCTAssertEqual(update.profiles.map(\.id), name == nil ? [] : [profile])
        XCTAssertEqual(update.profiles.first?.name, name)
        XCTAssertEqual(update.profiles.first?.active, active)
        event.fulfill()
      }
      XCTAssertNil(expected.next())
      closed.fulfill()
    }
    defer { observation.cancel() }
    XCTAssertFalse(node.messageTypes.contains("chrome"))
    let permissions = JSONValue.object([
      "screenRecording": .bool(true), "accessibility": .bool(true),
    ])
    await manager.updatePermissions(permissions)
    await manager.setHostId(UUID().uuidString)
    XCTAssertEqual(node.messages.last?["extension"].string, id)
    let pending = await manager.supportedCapabilities()
    XCTAssertFalse(pending.contains("node.chrome.v2"))
    node.output(
      #"{"type":"chromeProfiles","extension":"\#(id)","profiles":[{"profileId":"\#(profile)","name":"Work","active":1,"version":"0.1.0","compatible":true}]}"#
    )
    await fulfillment(of: [connected], timeout: 2)
    let ready = await manager.supportedCapabilities()
    XCTAssertTrue(ready.contains("node.chrome.v2"))
    await manager.manageChrome(profile: profile, name: nil)
    XCTAssertEqual(node.messages.last?["profile"].string, profile)
    node.output(
      #"{"type":"chromeProfiles","extension":"\#(id)","profiles":[{"profileId":"\#(profile)","name":"Personal","active":0,"version":"0.1.0","compatible":true}]}"#
    )
    await fulfillment(of: [renamed], timeout: 2)
    XCTAssertEqual(node.messageTypes.filter { $0 == "chrome" }.count, 1)
    await manager.updatePermissions(.object([
      "screenRecording": .bool(false), "accessibility": .bool(true),
    ]))
    await fulfillment(of: [cleared], timeout: 2)
    let after = await manager.supportedCapabilities()
    XCTAssertFalse(after.contains("node.chrome.v2"))
    await manager.updatePermissions(permissions)
    // A delayed stop acknowledgement must not be treated as a failed startup.
    XCTAssertEqual(node.messages.last?["type"].string, "configure")
    node.output(#"{"type":"chromeProfiles","extension":null,"profiles":[]}"#)
    await fulfillment(of: [resumed], timeout: 2)
    XCTAssertEqual(node.messages.last?["extension"].string, id)
    // The disconnected port can publish another empty snapshot after the listener stopped.
    node.output(#"{"type":"chromeProfiles","extension":null,"profiles":[]}"#)
    node.output(
      #"{"type":"chromeProfiles","extension":"\#(id)","profiles":[{"profileId":"\#(profile)","name":"Restored","active":0,"version":"0.1.0","compatible":true}]}"#
    )
    await fulfillment(of: [restored], timeout: 2)
    XCTAssertEqual(node.messageTypes.filter { $0 == "chrome" }.count, 3)
    await manager.setHostId(UUID().uuidString)
    await fulfillment(of: [detached, closed], timeout: 2, enforceOrder: true)
    await manager.stop()
  }

  func testChromeRecoversFromListenerFailureAndStopsOnNodeExit() async throws {
    let registration = try chromeRegistration()
    let id = registration.extensionID
    let recorder = NodeLaunchRecorder { message, node in
      guard message["type"].string == "chrome", message["extension"].string == id else { return }
      if node.messageTypes.filter({ $0 == "chrome" }).count == 1 {
        node.output(#"{"type":"chromeProfiles","extension":null,"profiles":[]}"#)
      } else {
        node.output(#"{"type":"chromeProfiles","extension":"\#(id)","profiles":[]}"#)
      }
    }
    let manager = makeManager(recorder)
    _ = await manager.start()
    await manager.updatePermissions(.object([
      "screenRecording": .bool(true), "accessibility": .bool(true),
    ]))
    await manager.setHostId(UUID().uuidString)
    let stream = await manager.configureChrome(registration)
    let updates = try XCTUnwrap(stream)
    let recovered = expectation(description: "Listening again with no connected profiles")
    let closed = expectation(description: "Node exit ended the session")
    let observation = Task {
      for await status in updates where status.notice == nil {
        XCTAssertTrue(status.profiles.isEmpty)
        recovered.fulfill()
      }
      closed.fulfill()
    }
    defer { observation.cancel() }
    await fulfillment(of: [recovered], timeout: 2)
    let capabilities = await manager.supportedCapabilities()
    XCTAssertTrue(capabilities.contains("node.chrome.v2"))
    try XCTUnwrap(recorder.processes.first).crash()
    await fulfillment(of: [closed], timeout: 2)
    let afterExit = await manager.supportedCapabilities()
    XCTAssertFalse(afterExit.contains("node.chrome.v2"))
    await manager.stop()
  }

  func testChromeManifestAcceptsStoreAndBundledOriginsOnlyInProduction() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let helper = URL(fileURLWithPath: "/bin/sh")
    XCTAssertNil(ChromeRegistration(extensionID: "../bad", development: true, helper: helper, support: root))
    let production = "poamihhgpdaecnbkadnjdbnnbbcjbjbc"
    let store = "bmognlenmkabmphpncckgpgihdapkief"
    let preview = "hhgdkphkgelbkkpkmhipademihjdgfcd"
    for (id, development) in [(preview, false), (production, true), (store, true), (store, false)] {
      XCTAssertNil(ChromeRegistration(
        extensionID: id, development: development, helper: helper, support: root))
    }
    for (id, development) in [(production, false), (preview, true)] {
      let registration = try XCTUnwrap(ChromeRegistration(
        extensionID: id, development: development, helper: helper, support: root))
      try registration.install()
    }
    let directory = root.appendingPathComponent("Google/Chrome/NativeMessagingHosts")
    for (host, ids) in [("ai.okou.chrome", [production, store]), ("ai.okou.chrome.dev", [preview])] {
      let data = try Data(contentsOf: directory.appendingPathComponent("\(host).json"))
      let value = try JSONDecoder().decode(JSONValue.self, from: data)
      XCTAssertEqual(value["name"].string, host)
      XCTAssertEqual(value["path"].string, helper.path)
      XCTAssertEqual(value["allowed_origins"], .array(ids.map { .string("chrome-extension://\($0)/") }))
    }
  }

  func testNativeScreenTracksHostAndSystemPermissions() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    await manager.updatePermissions(.object([
      "screenRecording": .bool(true), "accessibility": .bool(true),
    ]))
    let beforeHost = await manager.nativeScreenEnabled
    XCTAssertFalse(beforeHost)
    XCTAssertEqual(node.messages.last?["hostId"], JSONValue.null)
    let hostId = UUID().uuidString
    await manager.setHostId(hostId)
    let afterHost = await manager.nativeScreenEnabled
    XCTAssertTrue(afterHost)
    XCTAssertEqual(node.messages.last?["hostId"].string, hostId)
    let advertised = await manager.supportedCapabilities()
    XCTAssertTrue(advertised.contains("node.screen.v2"))

    for recording in [true, false] {
      await manager.updatePermissions(.object([
        "screenRecording": .bool(recording), "accessibility": .bool(!recording),
      ]))
      let partial = await manager.nativeScreenEnabled
      XCTAssertFalse(partial)
      let capabilities = await manager.supportedCapabilities()
      XCTAssertFalse(capabilities.contains("node.screen.v2"))
    }
    await manager.stop()
  }

  func testStartConfiguresNodeAndStopDrains() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)

    let started = await manager.start()
    XCTAssertTrue(started)

    await manager.setHostId("00000000-0000-0000-0000-000000000001")
    await manager.updateWorkspaces(["ws": "/Users/test/project"])
    let node = try XCTUnwrap(recorder.processes.first)
    let lastConfigure = try XCTUnwrap(node.messages.last)
    XCTAssertEqual(lastConfigure["type"].string, "configure")
    XCTAssertEqual(lastConfigure["hostId"].string, "00000000-0000-0000-0000-000000000001")
    XCTAssertEqual(lastConfigure["workspaces"].array?.count, 1)

    await manager.stop()
    XCTAssertEqual(node.messageTypes.last, "goaway")
    XCTAssertTrue(node.didCloseInput)
    let afterStop = await manager.isReady
    XCTAssertFalse(afterStop)
    XCTAssertEqual(recorder.processes.count, 1)
  }

  func testCancellingStartDoesNotStopTheSharedChild() async throws {
    let configured = expectation(description: "Child received its configuration")
    let recorder = NodeLaunchRecorder(automaticallyReady: false) { message, _ in
      if message["type"].string == "configure" { configured.fulfill() }
    }
    let manager = makeManager(recorder)
    let starting = Task { await manager.start() }
    await fulfillment(of: [configured], timeout: 2)
    let node = try XCTUnwrap(recorder.processes.first)
    starting.cancel()
    let cancelled = await starting.value
    XCTAssertFalse(cancelled)
    XCTAssertFalse(node.didCloseInput)

    node.ready()
    let started = await manager.start()
    XCTAssertTrue(started)
    XCTAssertEqual(recorder.processes.count, 1)
    await manager.stop()
  }

  func testStopDuringStartupReleasesCallerAndAllowsFreshLaunch() async throws {
    let launched = expectation(description: "First child launched")
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let manager = NodeProcessManager(launcher: { output, exit in
      let child = recorder.launch(onOutputLine: output, onExit: exit)
      if recorder.processes.count == 1 { launched.fulfill() } else { child.ready() }
      return child
    })
    let starting = Task { await manager.start() }
    await fulfillment(of: [launched], timeout: 2)
    await manager.stop()
    let started = await starting.value
    XCTAssertFalse(started)
    let first = try XCTUnwrap(recorder.processes.first)
    XCTAssertTrue(first.didCloseInput)
    let restarted = await manager.start()
    XCTAssertTrue(restarted)
    XCTAssertEqual(recorder.processes.count, 2)
    await manager.stop()
  }

  func testCrashedNodeRestartsAndRestoresConfiguration() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    let changes = LockedCounter()
    await manager.setReadinessObserver { changes.increment() }

    let started = await manager.start()
    XCTAssertTrue(started)
    await manager.setHostId("00000000-0000-0000-0000-000000000001")
    recorder.processes[0].crash()

    await waitUntil { recorder.processes.count == 2 }
    await waitUntil { await manager.isReady }
    XCTAssertEqual(recorder.processes.count, 2)
    let restored = try XCTUnwrap(recorder.processes[1].messages.first)
    XCTAssertEqual(restored["type"].string, "configure")
    XCTAssertEqual(restored["hostId"].string, "00000000-0000-0000-0000-000000000001")
    await waitUntil { changes.value >= 3 }
    XCTAssertGreaterThanOrEqual(changes.value, 3)

    await manager.stop()
  }

  func testNodeAdvertisesTunnelOnceTheNodeIsReady() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)

    let beforeStart = await manager.supportedCapabilities()
    XCTAssertEqual(beforeStart, [])
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    let started = await manager.supportedCapabilities()
    XCTAssertEqual(
      started,
      [
        "node.local-agent.v1",
        "node.resources.v1",
        "node.service.v1",
        "node.terminal.v1",
      ])

    // Revocation ends every session inside the node.
    await manager.revokeAccess()
    XCTAssertEqual(node.messageTypes.last, "accessRevoked")

    await manager.stop()
  }

  func testUnavailableNodeAdvertisesNothing() async {
    let manager = NodeProcessManager()
    let capabilities = await manager.supportedCapabilities()
    XCTAssertEqual(capabilities, [])
  }

  func testRaiseOpenFileLimitSucceeds() throws {
    let raised = try XCTUnwrap(NodeProcessManager.raiseOpenFileLimit())
    XCTAssertGreaterThanOrEqual(raised, 256)
  }

  func testTunnelV3AdvertisesOnlyAfterIrohTransportArrives() async throws {
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let manager = makeManager(recorder)
    let changes = LockedCounter()
    await manager.setReadinessObserver { changes.increment() }

    await manager.setInstallationId("11111111-1111-4111-8111-111111111111")
    let starting = Task { await manager.start() }
    await waitUntil { !recorder.processes.isEmpty }
    let node = try XCTUnwrap(recorder.processes.first)

    node.output(#"{"type":"ready","tunnelV3Version":3,"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#)
    _ = await starting.value

    // installationId is encoded in configure only when set.
    let initialConfigure = try XCTUnwrap(node.messages.first)
    XCTAssertEqual(initialConfigure["installationId"].string, "11111111-1111-4111-8111-111111111111")

    // Before irohTransport descriptor arrives, node.tunnel.v3 is not advertised yet.
    let beforeTransport = await manager.supportedCapabilities()
    XCTAssertFalse(beforeTransport.contains(NodeProcessManager.nodeTunnelV3Capability))
    let nilTransport = await manager.irohTransport
    XCTAssertNil(nilTransport)

    // Once irohTransport NDJSON arrives, both irohTransport and node.tunnel.v3 are exposed and observers fire.
    let observerCountBefore = changes.value
    node.output(
      #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","proofTimestamp":1800000000,"relayUrls":["https://wnam.relay.okou.site"],"directAddrs":["192.168.1.50:51820"]}}"#
    )
    await waitUntil { await manager.irohTransport != nil }
    let rawTransport = await manager.irohTransport
    let transport = try XCTUnwrap(rawTransport)
    XCTAssertEqual(
      transport["endpointId"].string,
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    let afterTransport = await manager.supportedCapabilities()
    XCTAssertTrue(afterTransport.contains(NodeProcessManager.nodeTunnelV3Capability))
    await waitUntil { changes.value > observerCountBefore }
    XCTAssertGreaterThan(changes.value, observerCountBefore)

    // Stop clears tunnelV3 state cleanly.
    await manager.stop()
    let clearedTransport = await manager.irohTransport
    XCTAssertNil(clearedTransport)
  }

  func testFreshIrohTransportRefreshesStaleProofAndAvoidsSpuriousObserverStorms() async throws {
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let manager = makeManager(recorder)
    let changes = expectation(description: "Readiness and the initial transport each notify once")
    changes.expectedFulfillmentCount = 2
    changes.assertForOverFulfill = true
    await manager.setReadinessObserver { changes.fulfill() }

    await manager.setInstallationId("11111111-1111-4111-8111-111111111111")
    let starting = Task { await manager.start() }
    await waitUntil { !recorder.processes.isEmpty }
    let node = try XCTUnwrap(recorder.processes.first)

    node.output(#"{"type":"ready","tunnelV3Version":3,"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#)
    _ = await starting.value

    // Initial fresh irohTransport fires the observer once.
    let nowSec = Int(Date().timeIntervalSince1970)
    node.output(
      #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"proof-1","proofTimestamp":\#(nowSec),"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#
    )
    await fulfillment(of: [changes], timeout: 2)

    // Proof-only refresh (new timestamp + proof, identical structural fields) updates cached
    // irohTransport WITHOUT re-triggering readinessObserver.
    node.output(
      #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"proof-2","proofTimestamp":\#(nowSec + 1),"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#
    )
    await waitUntil { await manager.irohTransport?["endpointProof"].string == "proof-2" }
    let cached = await manager.irohTransport
    XCTAssertEqual(cached?["endpointProof"].string, "proof-2")

    // Always requests a freshly signed proof even when cached proof is < 1 s old
    // (never reuses cached proof across registration/state calls).
    let freshTask = Task {
      await manager.freshIrohTransport(timeout: .seconds(2))
    }
    await waitUntil {
      node.messageTypes.filter { $0 == "refreshIrohTransport" }.count == 1
    }
    let renewedSec = Int(Date().timeIntervalSince1970)
    node.output(
      #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"fresh-proof-3","proofTimestamp":\#(renewedSec),"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#
    )
    let refreshed = await freshTask.value
    XCTAssertEqual(refreshed?["endpointProof"].string, "fresh-proof-3")
    XCTAssertEqual(refreshed?["proofTimestamp"].number, Double(renewedSec))

    // If the child does not answer within timeout, returns nil instead of falling back
    // to any cached proof (no 240 s cache window).
    let timedOut = await manager.freshIrohTransport(timeout: .milliseconds(80))
    XCTAssertNil(timedOut)
    XCTAssertEqual(node.messageTypes.filter { $0 == "refreshIrohTransport" }.count, 2)

    // API-delivered irohRelays + irohRelayToken are encoded in configure and omitted when empty.
    await manager.setIrohRelays(["https://wnam.relay.okou.site"], token: "okr1.payload.sig")
    let lastConfigure = try XCTUnwrap(node.messages.last)
    XCTAssertEqual(lastConfigure["type"].string, "configure")
    XCTAssertEqual(
      lastConfigure["irohRelays"].array?.compactMap(\.string),
      ["https://wnam.relay.okou.site"])
    XCTAssertEqual(lastConfigure["irohRelayToken"].string, "okr1.payload.sig")

    // Child `irohRelayRefresh` event triggers the relayRefreshObserver so HostRuntime fetches a new token.
    let relayRefreshes = LockedCounter()
    await manager.setRelayRefreshObserver { relayRefreshes.increment() }
    node.output(#"{"type":"irohRelayRefresh","reason":"HTTP 401 Unauthorized"}"#)
    await waitUntil { relayRefreshes.value == 1 }
    XCTAssertEqual(relayRefreshes.value, 1)

    await manager.stop()
  }
}

private final class LockedLines: @unchecked Sendable {
  private let lock = NSLock()
  private var lines: [String] = []

  func append(_ line: Data) {
    lock.withLock { lines.append(String(decoding: line, as: UTF8.self)) }
  }

  var values: [String] { lock.withLock { lines } }
}

private final class LockedCounter: @unchecked Sendable {
  private let lock = NSLock()
  private var count = 0

  func increment() { lock.withLock { count += 1 } }
  var value: Int { lock.withLock { count } }
}

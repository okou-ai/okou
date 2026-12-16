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

  func ready(trickle: Bool = false, tunnelV3: Bool = false) {
    if tunnelV3 {
      onOutputLine(
        Data(
          #"{"type":"ready","protocol":{"min":2,"max":2},"tunnelV3":true,"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#
            .utf8))
      return
    }
    if trickle {
      onOutputLine(Data(#"{"type":"ready","protocol":{"min":2,"max":2},"trickle":true}"#.utf8))
      return
    }
    onOutputLine(Data(#"{"type":"ready","protocol":{"min":2,"max":2}}"#.utf8))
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
  private let tunnelV3Ready: Bool
  private let onWrite: (@Sendable (JSONValue, FakeNodeProcess) -> Void)?

  init(
    automaticallyReady: Bool = true,
    tunnelV3Ready: Bool = false,
    onWrite: (@Sendable (JSONValue, FakeNodeProcess) -> Void)? = nil
  ) {
    self.automaticallyReady = automaticallyReady
    self.tunnelV3Ready = tunnelV3Ready
    self.onWrite = onWrite
  }

  func launch(
    onOutputLine: @escaping @Sendable (Data) -> Void,
    onExit: @escaping @Sendable () -> Void
  ) -> FakeNodeProcess {
    let process = FakeNodeProcess(
      onOutputLine: onOutputLine, onExit: onExit, onWrite: onWrite)
    lock.withLock { launched.append(process) }
    if automaticallyReady { process.ready(tunnelV3: tunnelV3Ready) }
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
      #"{"hostId":"00000000-0000-0000-0000-000000000001","nativeScreen":false,"permissions":{"accessibility":true,"screenRecording":false},"type":"configure","workspaces":[{"id":"ws-a","path":"/Users/test/a"},{"id":"ws-b","path":"/Users/test/b"}]}"#
    )

    // Ably delivers numbers as doubles; the node parses integral JSON numbers.
    let wake = NodeControlMessage.pipeWake(
      .object(["mode": .string("tunnel"), "port": .number(43_127), "exp": .number(1_767_225_600)])
    ).line
    XCTAssertEqual(
      String(decoding: wake.dropLast(), as: UTF8.self),
      #"{"payload":{"exp":1767225600,"mode":"tunnel","port":43127},"type":"pipeWake"}"#)
    XCTAssertEqual(
      String(decoding: NodeControlMessage.accessRevoked.line, as: UTF8.self),
      "{\"type\":\"accessRevoked\"}\n")
    XCTAssertEqual(
      String(decoding: NodeControlMessage.goaway(reason: "shutdown").line, as: UTF8.self),
      "{\"reason\":\"shutdown\",\"type\":\"goaway\"}\n")
  }

  func testReadyLineParsing() {
    XCTAssertTrue(
      NodeControlMessage.isReady(
        Data(#"{"type":"ready","protocol":{"min":2,"max":2}}"#.utf8)))
    XCTAssertFalse(
      NodeControlMessage.isReady(
        Data(#"{"type":"ready","protocol":{"min":1,"max":1}}"#.utf8)))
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

  func testNativeScreenTracksHostAndSystemPermissions() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    let executor = CommandExecutor(node: manager)
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    await manager.updatePermissions(.object([
      "screenRecording": .bool(true), "accessibility": .bool(true),
    ]))
    XCTAssertEqual(node.messages.last?["nativeScreen"].bool, false)
    await manager.setHostId(UUID().uuidString)
    XCTAssertEqual(node.messages.last?["nativeScreen"].bool, true)
    let advertised = await executor.supportedCapabilities()
    XCTAssertTrue(advertised.contains("node.screen.v2"))

    for recording in [true, false] {
      await manager.updatePermissions(.object([
        "screenRecording": .bool(recording), "accessibility": .bool(!recording),
      ]))
      XCTAssertEqual(node.messages.last?["nativeScreen"].bool, false)
      let capabilities = await executor.supportedCapabilities()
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

  func testRendezvousCredentialsStayOnStdinAndExitEndsTheSubscription() async throws {
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let manager = makeManager(recorder)
    let starting = Task { await manager.start() }
    await waitUntil { !recorder.processes.isEmpty }
    let node = try XCTUnwrap(recorder.processes.first)
    node.output(#"{"type":"ready","protocol":{"min":2,"max":2},"rendezvous":true}"#)
    _ = await starting.value
    let credentials = JSONValue.object(["key": .string("private"), "url": .string("wss://test")])
    let stream = await manager.rendezvous(credentials)
    var events = try XCTUnwrap(stream).makeAsyncIterator()
    XCTAssertEqual(node.messages.last, .object(["type": .string("rendezvous"), "credentials": credentials]))
    node.output(#"{"type":"rendezvous","event":"ready"}"#)
    let ready = await events.next()
    XCTAssertEqual(ready, "ready")
    node.crash()
    let end = await events.next()
    XCTAssertNil(end)
    await manager.stop()
  }

  func testTrickleSignalsAreForwardedOnlyToACapableNode() async throws {
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let manager = makeManager(recorder)
    let executor = CommandExecutor(node: manager)
    let starting = Task { await manager.start() }
    await waitUntil { !recorder.processes.isEmpty }
    let node = try XCTUnwrap(recorder.processes.first)
    node.ready(trickle: true)
    _ = await starting.value
    let capabilities = await executor.supportedCapabilities()
    XCTAssertTrue(capabilities.contains("node.webrtc.trickle.v1"))
    let offer = JSONValue.object(["kind": .string("offer")])
    await manager.forwardRtcSignal(pipeId: "pipe", data: offer)
    XCTAssertEqual(
      node.messages.last,
      .object(["type": .string("rtcSignal"), "pipeId": .string("pipe"), "data": offer]))
    await manager.stop()
  }

  func testExecutorForwardsWakesAndAdvertisesTunnelOnceTheNodeIsReady() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    let executor = CommandExecutor(node: manager)

    let beforeStart = await executor.supportedCapabilities()
    XCTAssertEqual(beforeStart, [])
    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    let started = await executor.supportedCapabilities()
    XCTAssertEqual(
      started,
      [
        NodeProcessManager.nodeTunnelCapability,
        "node.webrtc.v1",
        "node.resources.v1",
        "node.service.v1",
        "node.terminal.v1",
      ])

    let forwarded = await executor.handlePipeWake(.object(["mode": .string("tunnel")]))
    XCTAssertTrue(forwarded)
    let unknown = await executor.handlePipeWake(.object(["mode": .string("other")]))
    XCTAssertFalse(unknown)
    XCTAssertEqual(
      node.messages.filter { $0["type"].string == "pipeWake" }.compactMap {
        $0["payload"]["mode"].string
      },
      ["tunnel"])

    // Revocation ends every session inside the node.
    await executor.terminateActivePipes()
    XCTAssertEqual(node.messageTypes.last, "accessRevoked")

    await manager.stop()
  }

  func testUnavailableNodeAdvertisesNothing() async {
    let executor = CommandExecutor()
    let capabilities = await executor.supportedCapabilities()
    XCTAssertEqual(capabilities, [])
    let started = await executor.handlePipeWake(.object(["mode": .string("tunnel")]))
    XCTAssertFalse(started)
  }

  func testRaiseOpenFileLimitSucceeds() throws {
    let raised = try XCTUnwrap(CommandExecutor.raiseOpenFileLimit())
    XCTAssertGreaterThanOrEqual(raised, 256)
  }

  func testTunnelV3DefaultsOffAndAdvertisesOnlyAfterIrohTransportArrives() async throws {
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let manager = makeManager(recorder)
    let executor = CommandExecutor(node: manager)
    let changes = LockedCounter()
    await manager.setReadinessObserver { changes.increment() }

    await manager.setInstallationId("11111111-1111-4111-8111-111111111111")
    let starting = Task { await manager.start() }
    await waitUntil { !recorder.processes.isEmpty }
    let node = try XCTUnwrap(recorder.processes.first)

    // Ready without tunnelV3 must not advertise node.tunnel.v3.
    node.output(#"{"type":"ready","protocol":{"min":2,"max":2},"tunnelV3":true,"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#)
    _ = await starting.value

    // installationId is encoded in configure only when set.
    let initialConfigure = try XCTUnwrap(node.messages.first)
    XCTAssertEqual(initialConfigure["installationId"].string, "11111111-1111-4111-8111-111111111111")

    // Before irohTransport descriptor arrives, node.tunnel.v3 is not advertised yet.
    let beforeTransport = await executor.supportedCapabilities()
    XCTAssertFalse(beforeTransport.contains(NodeProcessManager.nodeTunnelV3Capability))
    let nilTransport = await manager.irohTransport
    XCTAssertNil(nilTransport)

    // Once irohTransport NDJSON arrives, both irohTransport and node.tunnel.v3 are exposed and observers fire.
    let observerCountBefore = changes.value
    node.output(
      #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","proofTimestamp":1800000000,"relayUrls":["https://relay.okou.ai"],"directAddrs":["192.168.1.50:51820"],"localBridge":{"wtPort":44101,"wsPort":44102,"wtCertSha256":"ccccccccccccccccccccccccccccccccccccccccccc","wtCertExp":1800604800,"bridgeSig":"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"}}}"#
    )
    await waitUntil { await manager.irohTransport != nil }
    let rawTransport = await manager.irohTransport
    let transport = try XCTUnwrap(rawTransport)
    XCTAssertEqual(
      transport["endpointId"].string,
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    XCTAssertEqual(transport["localBridge"]["wtPort"].number, 44101)
    let afterTransport = await executor.supportedCapabilities()
    XCTAssertTrue(afterTransport.contains(NodeProcessManager.nodeTunnelV3Capability))
    await waitUntil { changes.value > observerCountBefore }
    XCTAssertGreaterThan(changes.value, observerCountBefore)

    // Stop clears tunnelV3 state cleanly.
    await manager.stop()
    let clearedV3 = await manager.supportsTunnelV3
    let clearedTransport = await manager.irohTransport
    XCTAssertFalse(clearedV3)
    XCTAssertNil(clearedTransport)
  }

  func testFreshIrohTransportRefreshesStaleProofAndAvoidsSpuriousObserverStorms() async throws {
    let recorder = NodeLaunchRecorder(automaticallyReady: false)
    let manager = makeManager(recorder)
    let changes = LockedCounter()
    await manager.setReadinessObserver { changes.increment() }

    await manager.setInstallationId("11111111-1111-4111-8111-111111111111")
    let starting = Task { await manager.start() }
    await waitUntil { !recorder.processes.isEmpty }
    let node = try XCTUnwrap(recorder.processes.first)

    node.output(#"{"type":"ready","protocol":{"min":2,"max":2},"tunnelV3":true,"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"#)
    _ = await starting.value

    // Initial fresh irohTransport fires the observer once.
    let nowSec = Int(Date().timeIntervalSince1970)
    let beforeInitial = changes.value
    node.output(
      #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"proof-1","proofTimestamp":\#(nowSec),"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#
    )
    await waitUntil { await manager.irohTransport != nil }
    await waitUntil { changes.value > beforeInitial }
    let afterInitial = changes.value

    // Proof-only refresh (new timestamp + proof, identical structural fields) updates cached
    // irohTransport WITHOUT re-triggering readinessObserver.
    node.output(
      #"{"type":"irohTransport","irohTransport":{"endpointId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","endpointProof":"proof-2","proofTimestamp":\#(nowSec + 1),"relayUrls":[],"directAddrs":["127.0.0.1:51820"]}}"#
    )
    await waitUntil { await manager.irohTransport?["endpointProof"].string == "proof-2" }
    try? await Task.sleep(for: .milliseconds(50))
    XCTAssertEqual(changes.value, afterInitial)

    // Always requests a freshly signed proof even when cached proof is < 1 s old
    // (never reuses cached proof across registration/heartbeat calls).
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

    // API-delivered irohRelays are encoded in configure and omitted when empty.
    await manager.setIrohRelays(["https://relay.okou.ai"])
    let lastConfigure = try XCTUnwrap(node.messages.last)
    XCTAssertEqual(lastConfigure["type"].string, "configure")
    XCTAssertEqual(lastConfigure["irohRelays"].array?.compactMap(\.string), ["https://relay.okou.ai"])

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

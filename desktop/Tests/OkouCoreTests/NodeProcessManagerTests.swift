import Foundation
import XCTest

@testable import OkouCore

private final class FakeNodeProcess: NodeProcessHandle, @unchecked Sendable {
  private let lock = NSLock()
  private var lines: [JSONValue] = []
  private var inputClosed = false
  private var terminated = false
  private let onOutputLine: @Sendable (Data) -> Void
  private let onExit: @Sendable () -> Void

  init(
    onOutputLine: @escaping @Sendable (Data) -> Void,
    onExit: @escaping @Sendable () -> Void
  ) {
    self.onOutputLine = onOutputLine
    self.onExit = onExit
  }

  func write(_ data: Data) throws {
    let value = try JSONDecoder().decode(JSONValue.self, from: data)
    lock.withLock { lines.append(value) }
  }

  func closeInput() {
    lock.withLock { inputClosed = true }
    onExit()
  }

  func terminate() {
    lock.withLock { terminated = true }
    onExit()
  }

  func ready(port: Int) {
    onOutputLine(Data(#"{"type":"ready","port":\#(port),"protocol":{"min":1,"max":1}}"#.utf8))
  }

  func crash() {
    onExit()
  }

  var messages: [JSONValue] { lock.withLock { lines } }
  var messageTypes: [String] { messages.compactMap { $0["type"].string } }
  var didCloseInput: Bool { lock.withLock { inputClosed } }
}

private final class NodeLaunchRecorder: @unchecked Sendable {
  private let lock = NSLock()
  private var launched: [FakeNodeProcess] = []
  private let readyPort: Int?

  init(readyPort: Int? = 43_127) {
    self.readyPort = readyPort
  }

  func launch(
    onOutputLine: @escaping @Sendable (Data) -> Void,
    onExit: @escaping @Sendable () -> Void
  ) -> FakeNodeProcess {
    let process = FakeNodeProcess(onOutputLine: onOutputLine, onExit: onExit)
    lock.withLock { launched.append(process) }
    if let readyPort { process.ready(port: readyPort) }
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

  func testControlMessageEncodingMatchesNodeContract() throws {
    let configure = NodeControlMessage.configure(
      hostId: "00000000-0000-0000-0000-000000000001", localToken: "token",
      workspaces: ["ws-b": "/Users/test/b", "ws-a": "/Users/test/a"],
      permissions: .object([
        "accessibility": .bool(true), "screenRecording": .bool(false),
        "automation": .object([:]),
      ]),
      shellEnabled: true
    ).line
    XCTAssertEqual(configure.last, 0x0A)
    XCTAssertEqual(
      String(decoding: configure.dropLast(), as: UTF8.self),
      #"{"hostId":"00000000-0000-0000-0000-000000000001","localToken":"token","permissions":{"accessibility":true,"screenRecording":false},"shellEnabled":true,"type":"configure","workspaces":[{"id":"ws-a","path":"/Users/test/a"},{"id":"ws-b","path":"/Users/test/b"}]}"#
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
    XCTAssertEqual(
      NodeControlMessage.readyPort(
        Data(#"{"type":"ready","port":50123,"protocol":{"min":1,"max":1}}"#.utf8)),
      50_123)
    XCTAssertNil(
      NodeControlMessage.readyPort(
        Data(#"{"type":"ready","port":50123,"protocol":{"min":2,"max":3}}"#.utf8)))
    XCTAssertNil(
      NodeControlMessage.readyPort(
        Data(#"{"type":"ready","port":0,"protocol":{"min":1,"max":1}}"#.utf8)))
    XCTAssertNil(NodeControlMessage.readyPort(Data("not json".utf8)))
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

  func testStartConfiguresNodeAndStopDrains() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)

    let started = await manager.start()
    let endpoint = try XCTUnwrap(started)
    XCTAssertEqual(endpoint.port, 43_127)
    XCTAssertEqual(endpoint.token.count, 64)

    await manager.setHostId("00000000-0000-0000-0000-000000000001")
    await manager.updateWorkspaces(["ws": "/Users/test/project"])
    let node = try XCTUnwrap(recorder.processes.first)
    let lastConfigure = try XCTUnwrap(node.messages.last)
    XCTAssertEqual(lastConfigure["type"].string, "configure")
    XCTAssertEqual(lastConfigure["hostId"].string, "00000000-0000-0000-0000-000000000001")
    XCTAssertEqual(lastConfigure["localToken"].string, endpoint.token)
    XCTAssertEqual(lastConfigure["workspaces"].array?.count, 1)

    await manager.stop()
    XCTAssertEqual(node.messageTypes.last, "goaway")
    XCTAssertTrue(node.didCloseInput)
    let afterStop = await manager.currentEndpoint()
    XCTAssertNil(afterStop)
    XCTAssertEqual(recorder.processes.count, 1)
  }

  func testCrashedNodeRestartsAndRestoresConfiguration() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    let changes = LockedCounter()
    await manager.setEndpointObserver { changes.increment() }

    let started = await manager.start()
    let endpoint = try XCTUnwrap(started)
    await manager.setHostId("00000000-0000-0000-0000-000000000001")
    recorder.processes[0].crash()

    await waitUntil { recorder.processes.count == 2 }
    await waitUntil { await manager.currentEndpoint() != nil }
    XCTAssertEqual(recorder.processes.count, 2)
    let restarted = await manager.currentEndpoint()
    XCTAssertEqual(restarted, endpoint)
    let restored = try XCTUnwrap(recorder.processes[1].messages.first)
    XCTAssertEqual(restored["type"].string, "configure")
    XCTAssertEqual(restored["hostId"].string, "00000000-0000-0000-0000-000000000001")
    await waitUntil { changes.value >= 3 }
    XCTAssertGreaterThanOrEqual(changes.value, 3)

    await manager.stop()
  }

  func testExecutorForwardsWakesUnderShellPolicyAndAdvertisesTunnel() async throws {
    let recorder = NodeLaunchRecorder()
    let manager = makeManager(recorder)
    let executor = CommandExecutor(node: manager)

    // The node is not running yet: only legacy directories are advertised.
    let beforeStart = await executor.supportedCapabilities()
    XCTAssertEqual(beforeStart, [NodeProcessManager.directoriesPipeCapability])

    _ = await manager.start()
    let node = try XCTUnwrap(recorder.processes.first)
    let started = await executor.supportedCapabilities()
    XCTAssertEqual(
      started,
      [NodeProcessManager.directoriesPipeCapability, NodeProcessManager.nodeTunnelCapability])

    let blockedRemote = await executor.handlePipeWake(.object(["mode": .string("remote")]))
    XCTAssertFalse(blockedRemote)
    let tunnel = await executor.handlePipeWake(.object(["mode": .string("tunnel")]))
    XCTAssertTrue(tunnel)
    let directories = await executor.handlePipeWake(.object(["mode": .string("directories")]))
    XCTAssertTrue(directories)
    let unknown = await executor.handlePipeWake(.object(["mode": .string("other")]))
    XCTAssertFalse(unknown)

    await executor.configureShell(enabled: true, policyRevision: 1)
    let withShell = await executor.supportedCapabilities()
    XCTAssertTrue(withShell.contains(NodeProcessManager.pipeDirectCapability))
    let remote = await executor.handlePipeWake(.object(["mode": .string("remote")]))
    XCTAssertTrue(remote)
    XCTAssertEqual(
      node.messages.filter { $0["type"].string == "pipeWake" }.compactMap {
        $0["payload"]["mode"].string
      },
      ["tunnel", "directories", "remote"])

    // Disabling shell and revocation end every session inside the node.
    await executor.configureShell(enabled: false, policyRevision: 2)
    XCTAssertEqual(node.messageTypes.last, "accessRevoked")
    await executor.terminateActivePipes()
    XCTAssertEqual(node.messageTypes.filter { $0 == "accessRevoked" }.count, 2)

    await manager.stop()
  }

  func testUnavailableNodeAdvertisesNothing() async {
    let executor = CommandExecutor()
    let capabilities = await executor.supportedCapabilities()
    XCTAssertEqual(capabilities, [])
    let started = await executor.handlePipeWake(.object(["mode": .string("directories")]))
    XCTAssertFalse(started)
  }

  func testRaiseOpenFileLimitSucceeds() throws {
    let raised = try XCTUnwrap(CommandExecutor.raiseOpenFileLimit())
    XCTAssertGreaterThanOrEqual(raised, 256)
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

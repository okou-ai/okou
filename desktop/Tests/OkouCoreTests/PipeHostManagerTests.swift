import Foundation
import XCTest

@testable import OkouCore

private final class FakePipeHandle: PipeHostProcessHandle, @unchecked Sendable {
  private let lock = NSLock()
  private var terminatedCount = 0
  private var exitCallback: (@Sendable () -> Void)?

  init(onExit: @escaping @Sendable () -> Void) {
    self.exitCallback = onExit
  }

  func terminate() {
    let callback: (@Sendable () -> Void)? = lock.withLock {
      terminatedCount += 1
      let cb = exitCallback
      exitCallback = nil
      return cb
    }
    callback?()
  }

  var terminateCalls: Int {
    lock.withLock { terminatedCount }
  }
}

private final class LaunchRecorder: @unchecked Sendable {
  private let lock = NSLock()
  private var launched: [(request: PipeWakeRequest, handle: FakePipeHandle)] = []

  func launch(_ request: PipeWakeRequest, onExit: @escaping @Sendable () -> Void)
    -> FakePipeHandle
  {
    let handle = FakePipeHandle(onExit: onExit)
    lock.withLock {
      launched.append((request, handle))
    }
    return handle
  }

  var requests: [PipeWakeRequest] {
    lock.withLock { launched.map(\.request) }
  }

  var handles: [FakePipeHandle] {
    lock.withLock { launched.map(\.handle) }
  }
}

final class PipeHostManagerTests: XCTestCase {
  private func validToken(_ char: Character) -> String {
    String(repeating: char, count: 43)
  }

  private func makeWakePayload(
    pipeId: String,
    mode: String = "remote",
    relayUrl: String = "wss://pipe.okou.site",
    exp: Int64 = Int64(Date().timeIntervalSince1970) + 600
  ) -> JSONValue {
    .object([
      "pipeId": .string(pipeId),
      "sub": .string("org_test:user_test"),
      "port": .number(1),
      "exp": .number(Double(exp)),
      "hostSig": .string(validToken("B")),
      "mode": .string(mode),
      "relayUrl": .string(relayUrl),
    ])
  }

  func testPipeWakeRequestValidationAndHostUrl() {
    let pipeId = validToken("A")
    let payload = makeWakePayload(pipeId: pipeId, mode: "directories")
    let parsed = PipeWakeRequest.parse(payload)
    XCTAssertNotNil(parsed)
    XCTAssertEqual(parsed?.mode, .directories)
    XCTAssertEqual(parsed?.pipeId, pipeId)
    XCTAssertTrue(parsed?.hostUrl?.hasPrefix("wss://pipe.okou.site/v1/pipes/\(pipeId)?") == true)
    XCTAssertTrue(parsed?.hostUrl?.contains("role=host") == true)

    // Reject expired grants.
    let expired = makeWakePayload(pipeId: pipeId, exp: 1)
    XCTAssertNil(PipeWakeRequest.parse(expired))

    // Reject insecure non-loopback relay URLs.
    let plaintextScheme = "ws"
    let insecure = makeWakePayload(
      pipeId: pipeId, relayUrl: "\(plaintextScheme)://evil.example.com")
    XCTAssertNil(PipeWakeRequest.parse(insecure))

    // Allow loopback plaintext WebSocket for local development / tests.
    let loopback = makeWakePayload(
      pipeId: pipeId, relayUrl: "\(plaintextScheme)://127.0.0.1:8787")
    XCTAssertNotNil(PipeWakeRequest.parse(loopback))
  }

  func testExecutorCapabilitiesDeduplicationPermissionGateAndRevocation() async {
    let recorder = LaunchRecorder()
    let manager = PipeHostManager(launcher: { request, onExit in
      recorder.launch(request, onExit: onExit)
    })
    let executor = CommandExecutor(pipeHosts: manager)

    // Before shell is enabled, only directories.list and directories.pipe are advertised.
    let beforeShell = await executor.supportedCapabilities()
    XCTAssertTrue(beforeShell.contains("directories.list"))
    XCTAssertTrue(beforeShell.contains(PipeHostManager.directoriesPipeCapability))
    XCTAssertFalse(beforeShell.contains(PipeHostManager.pipeDirectCapability))

    // Remote pipe wake fails closed while shell is disabled.
    let blockedRemote = await executor.handlePipeWake(
      makeWakePayload(pipeId: validToken("R"), mode: "remote")
    )
    XCTAssertFalse(blockedRemote)
    XCTAssertEqual(recorder.requests.count, 0)

    // Directories pipe wake works even while shell is disabled.
    let dirPipeId = validToken("D")
    let startedDir = await executor.handlePipeWake(
      makeWakePayload(pipeId: dirPipeId, mode: "directories")
    )
    XCTAssertTrue(startedDir)
    // Duplicate wake for the same pipeId is deduplicated.
    let duplicateDir = await executor.handlePipeWake(
      makeWakePayload(pipeId: dirPipeId, mode: "directories")
    )
    XCTAssertFalse(duplicateDir)
    XCTAssertEqual(recorder.requests.count, 1)

    // Enabling shell advertises pipe.direct and allows concurrent remote pipes.
    await executor.configureShell(enabled: true, policyRevision: 1)
    let afterShell = await executor.supportedCapabilities()
    XCTAssertTrue(afterShell.contains(PipeHostManager.pipeDirectCapability))

    let remoteA = await executor.handlePipeWake(
      makeWakePayload(pipeId: validToken("1"), mode: "remote")
    )
    let remoteB = await executor.handlePipeWake(
      makeWakePayload(pipeId: validToken("2"), mode: "remote")
    )
    XCTAssertTrue(remoteA)
    XCTAssertTrue(remoteB)
    XCTAssertEqual(recorder.requests.count, 3)

    // Disabling shell terminates remote/forward pipes while leaving directories alive.
    await executor.configureShell(enabled: false, policyRevision: 2)
    XCTAssertEqual(recorder.handles[0].terminateCalls, 0)
    XCTAssertEqual(recorder.handles[1].terminateCalls, 1)
    XCTAssertEqual(recorder.handles[2].terminateCalls, 1)

    // Retiring sessions (accessRevoked / stop) terminates all remaining pipes.
    await executor.retireShellSessions(reason: "access_revoked")
    XCTAssertEqual(recorder.handles[0].terminateCalls, 1)
  }
}

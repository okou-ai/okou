import Darwin
import Foundation
import XCTest

@testable import OkouCore

@MainActor
final class ShellSessionsTests: XCTestCase {
  private let permission = "00000000-0000-4000-8000-000000000001"

  private func request(
    _ owner: ShellSessions, _ kind: String = "shell.cmd", _ payload: [String: JSONValue] = [:]
  ) async -> JSONValue {
    var body = payload
    body["shellPermissionId"] = .string(permission)
    body["waitMs"] = .number(1000)
    do {
      let payload = try JSONDecoder().decode(
        ComputerUseCommandClaim.Command.Payload.self,
        from: JSONEncoder().encode(JSONValue.object(body)))
      return await owner.execute(kind: .init(rawValue: kind), payload: payload, budget: 5)
    } catch {
      XCTFail("Invalid Shell payload: \(error)")
      return .null
    }
  }
  private func fixture(
    now: @escaping @Sendable () -> ContinuousClock.Instant = { .now },
    maximumLiveSessions: Int = ShellSessions.defaultMaximumLiveSessions
  ) async throws -> (ShellSessions, URL) {
    let home = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: home, withIntermediateDirectories: true)
    let owner = ShellSessions(
      home: home, now: now, maximumLiveSessions: maximumLiveSessions)
    await owner.configure(permissionId: permission, revision: 0)
    return (owner, home)
  }
  private func physicalPath(_ path: String) -> String {
    guard let resolved = realpath(path, nil) else { return path }
    defer { free(resolved) }
    return String(cString: resolved)
  }
  private func output(_ reply: JSONValue) -> String {
    String(
      decoding: Data(base64Encoded: reply["result"]["outputBase64"].string ?? "") ?? Data(),
      as: UTF8.self)
  }
  private func finish(_ owner: ShellSessions, _ initial: JSONValue) async -> JSONValue {
    var reply = initial
    for _ in 0..<10 {
      if reply["result"]["session"]["commandState"].string == "completed" { return reply }
      guard let id = reply["result"]["session"]["id"].string else { return reply }
      reply = await request(owner, "shell.cmd", ["sessionId": .string(id)])
    }
    return reply
  }

  func testPersistentHomeDirectoryEnvironmentAndExitStatus() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    try "precmd() { return 0; }\npreexec() { return 0; }\n".write(
      to: home.appendingPathComponent(".zshrc"), atomically: true, encoding: .utf8)
    let first = await finish(
      owner,
      await request(
        owner, "shell.cmd",
        ["command": .string("export OKOU_TEST_VALUE=retained; mkdir child; cd child; false")]))
    XCTAssertEqual(first["status"].string, "succeeded")
    XCTAssertEqual(first["result"]["session"]["initialCwd"].string, home.path)
    XCTAssertEqual(
      first["result"]["session"]["cwd"].string,
      physicalPath(home.appendingPathComponent("child").path))
    XCTAssertEqual(first["result"]["session"]["exitCode"].number, 1)
    let id = try XCTUnwrap(first["result"]["session"]["id"].string)
    let next = await finish(
      owner,
      await request(
        owner, "shell.cmd",
        ["sessionId": .string(id), "command": .string("printf '%s' $OKOU_TEST_VALUE")]))
    XCTAssertTrue(output(next).contains("retained"))
    XCTAssertFalse(output(next).contains("source '"))
    XCTAssertEqual(next["result"]["session"]["exitCode"].number, 0)
    let list = await request(owner, "shell.list")
    XCTAssertEqual(list["result"]["sessions"].array?.count, 1)
    let exited = await request(
      owner, "shell.cmd",
      ["sessionId": .string(id), "command": .string("printf 'last words'; exit 7")])
    XCTAssertTrue(output(exited).contains("last words"))
    XCTAssertEqual(exited["result"]["session"]["state"].string, "closed")
    XCTAssertEqual(exited["result"]["session"]["shellExitCode"].number, 7)
    XCTAssertEqual(exited["result"]["session"]["commandState"].string, "unknown")
    await owner.stop()
  }

  func testInteractiveInputAndObservationDoNotReplayOrKillForegroundJob() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    let first = await request(
      owner, "shell.cmd", ["command": .string("read -r answer; printf 'answer=%s' $answer")])
    XCTAssertEqual(first["result"]["session"]["commandState"].string, "running")
    let id = try XCTUnwrap(first["result"]["session"]["id"].string)
    let blocked = await request(
      owner, "shell.cmd", ["sessionId": .string(id), "command": .string("echo must-not-run")])
    XCTAssertEqual(blocked["error"]["code"].string, "shell_busy")
    let observed = await request(owner, "shell.cmd", ["sessionId": .string(id)])
    XCTAssertEqual(observed["result"]["session"]["commandState"].string, "running")
    _ = await request(owner, "shell.cmd", ["sessionId": .string(id), "input": .string("hello")])
    let completed = await finish(
      owner, await request(owner, "shell.cmd", ["sessionId": .string(id), "key": .string("Enter")]))
    XCTAssertTrue(output(completed).contains("answer=hello"))
    let sleeping = await request(
      owner, "shell.cmd", ["sessionId": .string(id), "input": .string("sleep 60\n")])
    XCTAssertEqual(sleeping["result"]["session"]["commandState"].string, "running")
    let interrupted = await finish(
      owner,
      await request(owner, "shell.cmd", ["sessionId": .string(id), "key": .string("Ctrl+C")]))
    XCTAssertEqual(interrupted["result"]["session"]["commandState"].string, "completed")
    await owner.stop()
  }

  func testPermissionRotationClosesSessionsAndRejectsQueuedInput() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    let first = await request(owner, "shell.cmd", ["command": .string("sleep 60")])
    XCTAssertEqual(first["result"]["session"]["state"].string, "open")
    await owner.configure(permissionId: nil, revision: 1)
    let replacementPermission = UUID().uuidString.lowercased()
    await owner.configure(permissionId: replacementPermission, revision: 2)
    await owner.configure(permissionId: permission, revision: 1)
    let replay = await request(owner, "shell.cmd", ["command": .string("touch should-not-exist")])
    XCTAssertEqual(replay["error"]["code"].string, "permission_denied")
    let count = await owner.count()
    XCTAssertEqual(count, 0)
    XCTAssertFalse(
      FileManager.default.fileExists(atPath: home.appendingPathComponent("should-not-exist").path))
    let oldSession = try XCTUnwrap(first["result"]["session"]["id"].string)
    let leaked = await owner.execute(
      kind: .shellStatus,
      payload: .init(sessionId: oldSession, shellPermissionId: replacementPermission), budget: 5)
    XCTAssertEqual(leaked["error"]["code"].string, "shell_unavailable")
    await owner.stop()
  }

  func testSuspendingAJobDoesNotInventACommandExit() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    let running = await request(owner, "shell.cmd", ["command": .string("sleep 60")])
    let id = try XCTUnwrap(running["result"]["session"]["id"].string)
    let suspended = await request(
      owner, "shell.cmd", ["sessionId": .string(id), "key": .string("Ctrl+Z")])
    XCTAssertEqual(suspended["result"]["session"]["state"].string, "open")
    XCTAssertEqual(suspended["result"]["session"]["commandState"].string, "unknown")
    XCTAssertEqual(suspended["result"]["session"]["exitCode"], .null)
    await owner.stop()
  }

  func testFailedStartupDoesNotDispatchCommandInput() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    try "exit 2\n".write(
      to: home.appendingPathComponent(".zshrc"), atomically: true, encoding: .utf8)
    let failed = await request(owner, "shell.cmd", ["command": .string("touch must-not-run")])
    XCTAssertEqual(failed["error"]["code"].string, "shell_unavailable")
    XCTAssertFalse(
      FileManager.default.fileExists(atPath: home.appendingPathComponent("must-not-run").path))
    await owner.stop()
  }

  func testNestedInteractiveShellCannotReportOuterCommandCompletion() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    let nested = await request(owner, "shell.cmd", ["command": .string("/bin/zsh -i")])
    let id = try XCTUnwrap(nested["result"]["session"]["id"].string)
    XCTAssertEqual(nested["result"]["session"]["commandState"].string, "running")
    let childCommand = await request(
      owner, "shell.cmd",
      ["sessionId": .string(id), "input": .string("printf 'child-output\\n'\n")])
    XCTAssertEqual(childCommand["result"]["session"]["commandState"].string, "running")
    let exited = await finish(
      owner,
      await request(owner, "shell.cmd", ["sessionId": .string(id), "input": .string("exit\n")]))
    XCTAssertEqual(exited["result"]["session"]["commandState"].string, "completed")
    await owner.stop()
  }

  func testExecReplacementKeepsInputAvailableWithoutCompletionEvidence() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    let replaced = await request(owner, "shell.cmd", ["command": .string("exec /bin/cat")])
    let id = try XCTUnwrap(replaced["result"]["session"]["id"].string)
    XCTAssertEqual(replaced["result"]["session"]["commandState"].string, "unknown")
    let echoed = await request(
      owner, "shell.cmd", ["sessionId": .string(id), "input": .string("exec-input\n")])
    XCTAssertTrue(output(echoed).contains("exec-input"))
    XCTAssertEqual(echoed["result"]["session"]["commandState"].string, "unknown")
    let exited = await request(
      owner, "shell.cmd", ["sessionId": .string(id), "key": .string("Ctrl+D")])
    XCTAssertEqual(exited["result"]["session"]["state"].string, "closed")
    await owner.stop()
  }

  func testShellDispatchAndStopRetireQueuedClaims() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    let executor = CommandExecutor(shells: owner)
    await executor.configureShell(enabled: true, policyRevision: 1)
    let capabilities = await executor.supportedCapabilities()
    let permission = try XCTUnwrap(capabilities.first { $0.hasPrefix("shell.permission:") })
      .dropFirst("shell.permission:".count)
    let time = "2026-10-15T00:00:00.000Z"
    let claim = ComputerUseCommandClaim.Command(
      id: "operation", kind: .shellCmd, status: .running, hostId: "computer", hostName: "Mac",
      payload: .init(command: "sleep 60", waitMs: 1000, shellPermissionId: String(permission)),
      timeoutMs: 25000, createdAt: time, claimedAt: time,
      completedAt: nil)
    let first = await executor.execute(claim, claimStarted: .now)
    XCTAssertEqual(first["status"].string, "succeeded")
    XCTAssertEqual(first["result"]["session"]["commandState"].string, "running")
    await executor.retireShellSessions()
    await executor.configureShell(enabled: false, policyRevision: 3)
    await executor.configureShell(enabled: true, policyRevision: 2)
    let advertised = await executor.supportedCapabilities()
    XCTAssertFalse(advertised.contains("shell.cmd"))
    let replay = await executor.execute(claim, claimStarted: .now)
    XCTAssertEqual(replay["error"]["code"].string, "permission_denied")
    let count = await owner.count()
    XCTAssertEqual(count, 0)
    await executor.stop()
  }

  func testShellPrependsBundledHelpersDirectoryToPathAfterUserZshrc() async throws {
    let home = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let helpers = home.appendingPathComponent("Helpers")
    try FileManager.default.createDirectory(at: helpers, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: home) }
    try "export PATH=/usr/bin:/bin\n".write(
      to: home.appendingPathComponent(".zshrc"), atomically: true, encoding: .utf8)
    let stub = helpers.appendingPathComponent("agent-desktop")
    try "#!/bin/sh\necho bundled-agent-desktop\n".write(
      to: stub, atomically: true, encoding: .utf8)
    try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: stub.path)
    let owner = ShellSessions(home: home, helpersDirectory: helpers)
    await owner.configure(permissionId: permission, revision: 1)
    let reply = await finish(
      owner,
      await request(
        owner, "shell.cmd", ["command": .string("command -v agent-desktop && agent-desktop")]))
    XCTAssertEqual(reply["status"].string, "succeeded")
    let text = output(reply)
    XCTAssertTrue(text.contains(stub.path), text)
    XCTAssertTrue(text.contains("bundled-agent-desktop"), text)
    await owner.stop()
  }

  func testBoundedNonConsumingOutput() async throws {
    let (owner, home) = try await fixture()
    defer { try? FileManager.default.removeItem(at: home) }
    let first = await finish(
      owner, await request(owner, "shell.cmd", ["command": .string("yes x | head -c 1200000")]))
    XCTAssertEqual(first["status"].string, "succeeded")
    let id = try XCTUnwrap(first["result"]["session"]["id"].string)
    let a = await request(owner, "shell.cmd", ["sessionId": .string(id), "cursor": .number(0)])
    let b = await request(owner, "shell.cmd", ["sessionId": .string(id), "cursor": .number(0)])
    XCTAssertEqual(a["result"]["outputBase64"], b["result"]["outputBase64"])
    XCTAssertGreaterThan(a["result"]["lostBytes"].number ?? 0, 0)
    XCTAssertLessThanOrEqual(
      Data(base64Encoded: a["result"]["outputBase64"].string ?? "")?.count ?? 0, 32768)
    await owner.stop()
  }

  func testSessionsAndBackgroundJobsOutliveInactivity() async throws {
    let skew = ClockSkew()
    let (owner, home) = try await fixture(now: { .now + skew.value })
    defer { try? FileManager.default.removeItem(at: home) }
    let started = await finish(
      owner, await request(owner, "shell.cmd", ["command": .string("sleep 600 & echo $! > job")]))
    XCTAssertEqual(started["result"]["session"]["exitCode"].number, 0)
    let id = try XCTUnwrap(started["result"]["session"]["id"].string)
    let job = try XCTUnwrap(
      pid_t(
        String(contentsOf: home.appendingPathComponent("job"), encoding: .utf8)
          .trimmingCharacters(in: .whitespacesAndNewlines)))
    skew.value = .seconds(86_400)
    let later = await request(owner, "shell.status", ["sessionId": .string(id)])
    XCTAssertEqual(later["result"]["session"]["state"].string, "open")
    XCTAssertEqual(kill(job, 0), 0)
    await owner.stop()
  }

  func testShellExportsIsolatedAgentDesktopHomeAndEmitsLifecycleEvents() async throws {
    let home = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: home, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: home) }

    let recorder = LifecycleRecorder()
    let owner = ShellSessions(home: home, onLifecycle: { event in recorder.record(event) })
    await owner.configure(permissionId: permission, revision: 1)

    let reply = await finish(
      owner,
      await request(
        owner, "shell.cmd",
        ["command": .string("printf '%s' \"$AGENT_DESKTOP_HOME\" > agent_home")]))
    XCTAssertEqual(reply["status"].string, "succeeded")
    let id = try XCTUnwrap(reply["result"]["session"]["id"].string)
    let exportedPath = try String(
      contentsOf: home.appendingPathComponent("agent_home"), encoding: .utf8
    ).trimmingCharacters(in: .whitespacesAndNewlines)
    XCTAssertFalse(exportedPath.isEmpty)
    XCTAssertTrue(FileManager.default.fileExists(atPath: exportedPath))

    await owner.stop()
    let events = recorder.all()
    let openedHome = events.compactMap { event -> URL? in
      if case .opened(let sessionId, let dir) = event, sessionId == id { return dir }
      return nil
    }.first
    let closedHome = events.compactMap { event -> URL? in
      if case .closed(let sessionId, let dir, _) = event, sessionId == id { return dir }
      return nil
    }.first
    XCTAssertEqual(openedHome?.path, exportedPath)
    XCTAssertEqual(closedHome?.path, exportedPath)
    XCTAssertTrue(events.contains(.activity(shellSessionId: id)))
    if let closedHome { try? FileManager.default.removeItem(at: closedHome) }
  }

  func testRaiseOpenFileLimitMeetsOpenMaxCap() throws {
    let raised = try XCTUnwrap(ShellSessions.raiseOpenFileLimit())
    var rl = rlimit()
    XCTAssertEqual(getrlimit(RLIMIT_NOFILE, &rl), 0)
    let expected = min(rl.rlim_max, rlim_t(10_240))
    XCTAssertGreaterThanOrEqual(rlim_t(raised), expected)
    XCTAssertEqual(rl.rlim_cur, rlim_t(raised))
  }

  func testSessionLimitEvictsLeastRecentlyUsedIdleSessionAndProtectsBusySessions() async throws {
    let (owner, home) = try await fixture(maximumLiveSessions: 2)
    defer { try? FileManager.default.removeItem(at: home) }

    let first = await finish(
      owner, await request(owner, "shell.cmd", ["command": .string("echo first"), "newSession": .bool(true)]))
    let firstId = try XCTUnwrap(first["result"]["session"]["id"].string)
    let second = await finish(
      owner, await request(owner, "shell.cmd", ["command": .string("echo second"), "newSession": .bool(true)]))
    let secondId = try XCTUnwrap(second["result"]["session"]["id"].string)

    // Invalid cwd at capacity must fail without evicting any idle session.
    let badCwd = await request(
      owner, "shell.cmd",
      ["command": .string("echo nope"), "newSession": .bool(true), "cwd": .string("/nonexistent-okou-dir")])
    XCTAssertEqual(badCwd["error"]["code"].string, "invalid_arguments")
    let countAfterBadCwd = await owner.count()
    XCTAssertEqual(countAfterBadCwd, 2)

    // Interact with the first session so the second becomes least recently used.
    _ = await finish(
      owner,
      await request(owner, "shell.cmd", ["sessionId": .string(firstId), "command": .string("echo touch")]))

    // Creating a third session evicts the least recently used idle session (second).
    let third = await finish(
      owner, await request(owner, "shell.cmd", ["command": .string("echo third"), "newSession": .bool(true)]))
    XCTAssertEqual(third["status"].string, "succeeded")
    let thirdId = try XCTUnwrap(third["result"]["session"]["id"].string)

    let secondStatus = await request(owner, "shell.status", ["sessionId": .string(secondId)])
    XCTAssertEqual(secondStatus["result"]["session"]["state"].string, "closed")
    XCTAssertEqual(secondStatus["result"]["session"]["closeReason"].string, "evicted")

    let firstStatus = await request(owner, "shell.status", ["sessionId": .string(firstId)])
    XCTAssertEqual(firstStatus["result"]["session"]["state"].string, "open")

    // When all live sessions have active foreground commands, none may be evicted.
    _ = await request(owner, "shell.cmd", ["sessionId": .string(firstId), "command": .string("sleep 60")])
    _ = await request(owner, "shell.cmd", ["sessionId": .string(thirdId), "command": .string("sleep 60")])
    let blocked = await request(
      owner, "shell.cmd", ["command": .string("echo fourth"), "newSession": .bool(true)])
    XCTAssertEqual(blocked["error"]["code"].string, "shell_unavailable")
    let countWhileBusy = await owner.count()
    XCTAssertEqual(countWhileBusy, 2)
    await owner.stop()
  }
}

private final class LifecycleRecorder: @unchecked Sendable {
  private let lock = NSLock()
  private var events: [ShellSessionLifecycleEvent] = []
  func record(_ event: ShellSessionLifecycleEvent) {
    lock.withLock { events.append(event) }
  }
  func all() -> [ShellSessionLifecycleEvent] {
    lock.withLock { events }
  }
}

private final class ClockSkew: @unchecked Sendable {
  private let lock = NSLock()
  private var offset = Duration.zero
  var value: Duration {
    get { lock.withLock { offset } }
    set { lock.withLock { offset = newValue } }
  }
}

import Foundation
import XCTest

@testable import OkouCore

final class CommandLogEntryTests: XCTestCase {
  private func makeTempDir() throws -> URL {
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("okou-command-log-test-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
  }

  private func base64(_ text: String) -> String {
    Data(text.utf8).base64EncodedString()
  }

  func testShellCommandDecodesBase64AndStripsAnsi() {
    let started = Date(timeIntervalSince1970: 1_765_350_000)
    let completed = started.addingTimeInterval(1.4)
    let rawOutput = "\u{1B}[32mPASS\u{1B}[0m\r\n\u{1B}]0;title\u{07}line 1\rline 2\n"

    let command = CommandLog(
      id: "cmd-1",
      kind: "shell.cmd",
      payload: .object([
        "command": .string("pnpm --filter @okou/desktop test"),
        "cwd": .string("/Users/ethan/Projects/okou"),
      ]),
      startedAt: started,
      completedAt: completed,
      response: .object([
        "status": .string("succeeded"),
        "result": .object([
          "outputBase64": .string(base64(rawOutput)),
          "session": .object([
            "id": .string("sess-1"),
            "cwd": .string("/Users/ethan/Projects/okou"),
            "commandState": .string("completed"),
            "exitCode": .number(1),
          ]),
        ]),
      ]))

    let entries = CommandLogEntry.buildTimeline(
      commands: [command], homePath: "/Users/ethan")

    XCTAssertEqual(entries.count, 1)
    let entry = entries[0]
    XCTAssertEqual(entry.title, "pnpm --filter @okou/desktop test")
    XCTAssertTrue(entry.isMonospaceTitle)
    XCTAssertEqual(entry.status, .failed)
    XCTAssertEqual(entry.workingDirectory, "~/Projects/okou")
    XCTAssertEqual(entry.durationText(), "1.4s")
    XCTAssertEqual(
      entry.content,
      .output(text: "PASS\nline 2\n", errorText: nil, truncatedPath: nil))
  }

  func testShellCursorObservationMergesIntoParentCommand() {
    let t0 = Date(timeIntervalSince1970: 1_765_350_100)
    let t1 = t0.addingTimeInterval(0.5)
    let t2 = t0.addingTimeInterval(1.2)

    let initial = CommandLog(
      id: "cmd-initial",
      kind: "shell.cmd",
      payload: .object(["command": .string("go test ./...")]),
      startedAt: t0,
      completedAt: t1,
      response: .object([
        "status": .string("succeeded"),
        "result": .object([
          "outputBase64": .string(base64("running...\n")),
          "session": .object([
            "id": .string("sess-9"),
            "cwd": .string("/Users/ethan/app"),
            "commandState": .string("running"),
          ]),
        ]),
      ]))

    let observe = CommandLog(
      id: "cmd-observe",
      kind: "shell.cmd",
      payload: .object(["sessionId": .string("sess-9"), "cursor": .number(11)]),
      startedAt: t1,
      completedAt: t2,
      response: .object([
        "status": .string("succeeded"),
        "result": .object([
          "outputBase64": .string(base64("ok\n")),
          "session": .object([
            "id": .string("sess-9"),
            "cwd": .string("/Users/ethan/app"),
            "commandState": .string("completed"),
            "exitCode": .number(0),
          ]),
        ]),
      ]))

    // HostRuntime stores newest first.
    let entries = CommandLogEntry.buildTimeline(
      commands: [observe, initial], homePath: "/Users/ethan")

    XCTAssertEqual(entries.count, 1)
    XCTAssertEqual(entries[0].id, "cmd-initial")
    XCTAssertEqual(entries[0].status, .succeeded)
    XCTAssertEqual(entries[0].completedAt, t2)
    XCTAssertEqual(
      entries[0].content,
      .output(text: "running...\nok\n", errorText: nil, truncatedPath: nil))
  }

  func testInternalPipeHostWakeAndBookkeepingCommandsAreFiltered() {
    let now = Date(timeIntervalSince1970: 1_765_350_200)
    let wake = CommandLog(
      id: "cmd-wake",
      kind: "shell.cmd",
      payload: .object([
        "command": .string(
          "mkdir -p \"$HOME/.okou/pipe\" && okou-gateway pipe-host --mode remote --daemonize && echo \"okou-pipe-host-ready-$((40 + 2))\"; exit"
        )
      ]),
      startedAt: now,
      completedAt: now,
      response: .object(["status": .string("succeeded")]))
    let list = CommandLog(
      id: "cmd-list",
      kind: "shell.list",
      payload: .object([:]),
      startedAt: now.addingTimeInterval(1),
      completedAt: now.addingTimeInterval(1),
      response: .object(["status": .string("succeeded")]))
    let userCmd = CommandLog(
      id: "cmd-user",
      kind: "shell.cmd",
      payload: .object(["command": .string("git status -sb")]),
      startedAt: now.addingTimeInterval(2),
      completedAt: now.addingTimeInterval(2.1),
      response: .object([
        "status": .string("succeeded"),
        "result": .object(["outputBase64": .string(base64("## main\n"))]),
      ]))

    let entries = CommandLogEntry.buildTimeline(
      commands: [userCmd, list, wake], homePath: "/Users/ethan")

    XCTAssertEqual(entries.map(\.id), ["cmd-user"])
  }

  func testDirectoriesListFormatsCleanFolderRows() {
    let now = Date(timeIntervalSince1970: 1_765_350_300)
    let listDir = CommandLog(
      id: "cmd-dir",
      kind: "directories.list",
      payload: .object(["path": .string("/Users/ethan/Downloads")]),
      startedAt: now,
      completedAt: now.addingTimeInterval(0.04),
      response: .object([
        "status": .string("succeeded"),
        "result": .object([
          "path": .string("/Users/ethan/Downloads"),
          "directories": .array([
            .object(["name": .string("Archive"), "path": .string("/Users/ethan/Downloads/Archive")]),
            .object(["name": .string("Specs"), "path": .string("/Users/ethan/Downloads/Specs")]),
          ]),
        ]),
      ]))

    let entries = CommandLogEntry.buildTimeline(commands: [listDir], homePath: "/Users/ethan")

    XCTAssertEqual(entries.count, 1)
    XCTAssertEqual(entries[0].title, "List ~/Downloads")
    XCTAssertFalse(entries[0].isMonospaceTitle)
    XCTAssertEqual(
      entries[0].content,
      .details([
        CommandLogDetailRow(label: "Archive", value: ""),
        CommandLogDetailRow(label: "Specs", value: ""),
      ]))
  }

  func testRemoteActivityReaderMergesExecLifecycleAndFormatsRemoteOperations() throws {
    let dir = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let stdoutURL = dir.appendingPathComponent("stdout")
    let stderrURL = dir.appendingPathComponent("stderr")
    try "hello stdout\n".write(to: stdoutURL, atomically: true, encoding: .utf8)
    try "\u{1B}[31mwarn stderr\u{1B}[0m\n".write(to: stderrURL, atomically: true, encoding: .utf8)

    let lines = [
      #"{"id":"job-1","kind":"exec","status":"running","command":"rg foo ./src","cwd":"/Users/ethan/repo","pid":42100,"startedAt":"2026-12-10T07:00:00Z"}"#,
      #"{"id":"job-1","kind":"exec","status":"exited","exitCode":0,"startedAt":"2026-12-10T07:00:00Z","finishedAt":"2026-12-10T07:00:02Z","remoteStdoutPath":"\#(stdoutURL.path)","remoteStderrPath":"\#(stderrURL.path)","stdoutTruncated":true}"#,
      #"{"id":"job-2","kind":"exec","status":"running","command":"go test ./...","cwd":"/Users/ethan/repo","pid":42199,"startedAt":"2026-12-10T07:01:00Z","stdout":"running...\n"}"#,
      #"{"id":"up-1","kind":"upload","status":"succeeded","destination":"/Users/ethan/repo/review.py","bytesTransferred":4915,"startedAt":"2026-12-10T07:02:00Z","finishedAt":"2026-12-10T07:02:01Z"}"#,
      #"{"id":"down-1","kind":"download","status":"succeeded","source":"/Users/ethan/repo/coverage.out","bytes":190873,"startedAt":"2026-12-10T07:03:00Z","finishedAt":"2026-12-10T07:03:01Z"}"#,
      #"{"id":"pipe-1","kind":"pipe","status":"running","host":"localhost","port":3000,"startedAt":"2026-12-10T07:04:00Z"}"#,
    ]
    let logURL = dir.appendingPathComponent("activity.jsonl")
    try (lines.joined(separator: "\n") + "\n").write(to: logURL, atomically: true, encoding: .utf8)

    let entries = RemoteActivityReader.load(from: logURL, homePath: "/Users/ethan")

    XCTAssertEqual(entries.map(\.id), ["pipe-1", "down-1", "up-1", "job-2", "job-1"])

    let pipeEntry = entries[0]
    XCTAssertEqual(pipeEntry.title, "Forward localhost:3000")
    XCTAssertFalse(pipeEntry.isMonospaceTitle)
    XCTAssertEqual(
      pipeEntry.content,
      .details([
        CommandLogDetailRow(label: "Address", value: "localhost:3000"),
        CommandLogDetailRow(label: "Status", value: "Open"),
      ]))

    let downEntry = entries[1]
    XCTAssertEqual(downEntry.title, "Download coverage.out")
    XCTAssertEqual(
      downEntry.content,
      .details([
        CommandLogDetailRow(label: "Source", value: "~/repo/coverage.out"),
        CommandLogDetailRow(label: "Size", value: "186.4 KB"),
      ]))

    let upEntry = entries[2]
    XCTAssertEqual(upEntry.title, "Upload review.py")
    XCTAssertEqual(
      upEntry.content,
      .details([
        CommandLogDetailRow(label: "Destination", value: "~/repo/review.py"),
        CommandLogDetailRow(label: "Size", value: "4.8 KB"),
      ]))

    let runningExec = entries[3]
    XCTAssertEqual(runningExec.status, .running)
    XCTAssertEqual(runningExec.stoppablePID, 42199)

    let finishedExec = entries[4]
    XCTAssertEqual(finishedExec.title, "rg foo ./src")
    XCTAssertEqual(finishedExec.status, .succeeded)
    XCTAssertNil(finishedExec.stoppablePID)
    XCTAssertEqual(finishedExec.workingDirectory, "~/repo")
    XCTAssertEqual(
      finishedExec.content,
      .output(text: "hello stdout\n", errorText: "warn stderr\n", truncatedPath: stdoutURL.path))
  }

  func testTimelineMergesRuntimeAndRemoteEntriesNewestFirst() {
    let t0 = Date(timeIntervalSince1970: 1_765_351_000)
    let runtimeCmd = CommandLog(
      id: "cmd-old",
      kind: "shell.cmd",
      payload: .object(["command": .string("ls")]),
      startedAt: t0,
      completedAt: t0.addingTimeInterval(0.1),
      response: .object(["status": .string("succeeded")]))
    let remoteEntry = CommandLogEntry(
      id: "remote-new",
      title: "go test ./...",
      isMonospaceTitle: true,
      status: .succeeded,
      startedAt: t0.addingTimeInterval(5),
      completedAt: t0.addingTimeInterval(6),
      content: .output(text: "ok\n", errorText: nil, truncatedPath: nil))

    let entries = CommandLogEntry.buildTimeline(
      commands: [runtimeCmd],
      remoteEntries: [remoteEntry],
      homePath: "/Users/ethan",
      limit: 1)

    XCTAssertEqual(entries.map(\.id), ["remote-new"])
  }

  func testCompactTitleAndExpandableCommandHelpers() {
    let now = Date(timeIntervalSince1970: 1_765_351_000)
    let multiline = CommandLogEntry(
      id: "multi",
      title: "Inspect test files",
      command: "set -e\n  mkdir -p /tmp/test\n  echo done\n",
      isMonospaceTitle: false,
      status: .succeeded,
      startedAt: now,
      content: .output(text: "done\n", errorText: nil, truncatedPath: nil))
    XCTAssertEqual(multiline.compactTitle, "Inspect test files")
    XCTAssertEqual(multiline.commandLineCount, 3)
    XCTAssertTrue(multiline.canExpandCommand)
    XCTAssertTrue(multiline.shouldShowCommandSection)

    let twoLine = CommandLogEntry(
      id: "two-line",
      title: "Check status",
      command: "echo one\necho two",
      isMonospaceTitle: false,
      status: .succeeded,
      startedAt: now,
      content: .output(text: "one\ntwo\n", errorText: nil, truncatedPath: nil))
    XCTAssertEqual(twoLine.commandLineCount, 2)
    XCTAssertFalse(twoLine.canExpandCommand)
    XCTAssertTrue(twoLine.shouldShowCommandSection)

    let longSingle = CommandLogEntry(
      id: "long",
      title: String(repeating: "a", count: 160),
      isMonospaceTitle: true,
      status: .succeeded,
      startedAt: now,
      content: .output(text: "", errorText: nil, truncatedPath: nil))
    XCTAssertEqual(longSingle.commandLineCount, 1)
    XCTAssertTrue(longSingle.canExpandCommand)
    XCTAssertTrue(longSingle.shouldShowCommandSection)

    let shortOneLiner = CommandLogEntry(
      id: "short",
      title: "git status",
      isMonospaceTitle: true,
      status: .succeeded,
      startedAt: now,
      content: .output(text: "", errorText: nil, truncatedPath: nil))
    XCTAssertFalse(shortOneLiner.canExpandCommand)
    XCTAssertFalse(shortOneLiner.shouldShowCommandSection)

    let uploadEntry = CommandLogEntry(
      id: "upload",
      title: "Upload " + String(repeating: "x", count: 160),
      isMonospaceTitle: false,
      status: .succeeded,
      startedAt: now,
      content: .details([]))
    XCTAssertFalse(uploadEntry.canExpandCommand)
    XCTAssertFalse(uploadEntry.shouldShowCommandSection)
  }

  func testRemoteActivityReaderUsesReasonAsTitleAcrossAllKinds() throws {
    let dir = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let lines = [
      #"{"id":"exec-r","kind":"exec","status":"exited","reason":"Run transport tests","command":"pnpm test\necho ok\necho done","exitCode":0,"startedAt":"2026-12-10T07:00:00Z","finishedAt":"2026-12-10T07:00:01Z","stdout":"ok\n"}"#,
      #"{"id":"up-r","kind":"upload","status":"succeeded","reason":"Upload preview build","destination":"/Users/ethan/Desktop/app.zip","bytesTransferred":1024,"startedAt":"2026-12-10T07:01:00Z","finishedAt":"2026-12-10T07:01:01Z"}"#,
      #"{"id":"pipe-r","kind":"pipe","status":"running","reason":"Preview local Vite server","host":"localhost","port":5173,"startedAt":"2026-12-10T07:02:00Z"}"#,
    ]
    let logURL = dir.appendingPathComponent("activity.jsonl")
    try (lines.joined(separator: "\n") + "\n").write(to: logURL, atomically: true, encoding: .utf8)

    let entries = RemoteActivityReader.load(from: logURL, homePath: "/Users/ethan")
    XCTAssertEqual(entries.map(\.id), ["pipe-r", "up-r", "exec-r"])

    XCTAssertEqual(entries[0].title, "Preview local Vite server")
    XCTAssertFalse(entries[0].isMonospaceTitle)

    XCTAssertEqual(entries[1].title, "Upload preview build")
    XCTAssertEqual(
      entries[1].content,
      .details([
        CommandLogDetailRow(label: "Action", value: "Upload"),
        CommandLogDetailRow(label: "Destination", value: "~/Desktop/app.zip"),
        CommandLogDetailRow(label: "Size", value: "1.0 KB"),
      ]))

    XCTAssertEqual(entries[2].title, "Run transport tests")
    XCTAssertFalse(entries[2].isMonospaceTitle)
    XCTAssertEqual(entries[2].command, "pnpm test\necho ok\necho done")
    XCTAssertTrue(entries[2].canExpandCommand)
  }

  func testLogsLayoutClampsAndPersistsDimensions() throws {
    let dir = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let preferences = try Preferences(directory: dir)
    XCTAssertEqual(
      LogsLayout.persistedSidebarWidth(from: preferences), LogsLayout.defaultSidebarWidth)
    XCTAssertEqual(
      LogsLayout.persistedDetailHeight(from: preferences), LogsLayout.defaultDetailHeight)

    XCTAssertEqual(LogsLayout.clampedSidebarWidth(100, containerWidth: 1024), 170)
    XCTAssertEqual(LogsLayout.clampedSidebarWidth(800, containerWidth: 1024), 564)
    XCTAssertEqual(LogsLayout.clampedSidebarWidth(432.6, containerWidth: 1400), 433)
    XCTAssertEqual(LogsLayout.clampedSidebarWidth(.nan, containerWidth: 500), 170)

    XCTAssertEqual(LogsLayout.clampedDetailHeight(90, containerHeight: 620), 160)
    XCTAssertEqual(LogsLayout.clampedDetailHeight(500, containerHeight: 620), 440)
    XCTAssertEqual(LogsLayout.clampedDetailHeight(284.4, containerHeight: 700), 284)

    try preferences.set([
      LogsLayout.sidebarWidthKey: .number(280),
      LogsLayout.detailHeightKey: .number(310),
    ])
    let reloaded = try Preferences(directory: dir)
    XCTAssertEqual(LogsLayout.persistedSidebarWidth(from: reloaded), 280)
    XCTAssertEqual(LogsLayout.persistedDetailHeight(from: reloaded), 310)
  }

  func testThreadSummariesAndFilteringAcrossRuntimeAndRemoteLogs() throws {
    let dir = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let logURL = dir.appendingPathComponent("activity.jsonl")
    let lines = [
      #"{"id":"exec-t1","kind":"exec","status":"exited","reason":"Build preview","command":"swift build","cwd":"/Users/ethan/okou","threadId":"thread-aaa-1111","threadTitle":"Desktop Logs polish","exitCode":0,"startedAt":"2026-12-10T08:02:00Z","finishedAt":"2026-12-10T08:02:03Z","stdout":"ok\n"}"#,
      #"{"id":"pipe-t2","kind":"pipe","status":"running","reason":"Forward Vite","host":"localhost","port":5173,"threadId":"thread-bbb-2222","threadTitle":"Preview server","startedAt":"2026-12-10T08:03:00Z"}"#,
      #"{"id":"up-legacy","kind":"upload","status":"succeeded","reason":"Upload archive","destination":"/tmp/app.zip","bytesTransferred":2048,"startedAt":"2026-12-10T08:01:00Z","finishedAt":"2026-12-10T08:01:02Z"}"#,
    ]
    try (lines.joined(separator: "\n") + "\n").write(to: logURL, atomically: true, encoding: .utf8)

    let remoteEntries = RemoteActivityReader.load(from: logURL, homePath: "/Users/ethan")
    let runtimeCommand = CommandLog(
      id: "shell-t1",
      kind: "shell.cmd",
      payload: .object(["command": .string("ls -la ~/workspaces")]),
      startedAt: Date(timeIntervalSince1970: 1_765_353_840),
      completedAt: Date(timeIntervalSince1970: 1_765_353_841),
      response: .object([
        "status": .string("succeeded"),
        "result": .object([
          "outputBase64": .string(base64("total 0\n")),
          "session": .object([
            "id": .string("sess-1"),
            "cwd": .string("/Users/ethan"),
            "commandState": .string("completed"),
            "exitCode": .number(0),
          ]),
        ]),
      ]),
      threadId: "thread-aaa-1111",
      threadTitle: "Desktop Logs polish")

    let entries = CommandLogEntry.buildTimeline(
      commands: [runtimeCommand], remoteEntries: remoteEntries, homePath: "/Users/ethan")
    XCTAssertEqual(entries.count, 4)

    let summaries = CommandLogEntry.threadSummaries(from: entries)
    XCTAssertEqual(summaries.map(\.title), ["Preview server", "Desktop Logs polish", "Other"])
    XCTAssertEqual(summaries.map(\.count), [1, 2, 1])
    XCTAssertEqual(summaries[0].runningCount, 1)

    let t1Entries = CommandLogEntry.filtered(
      entries, thread: .thread("thread-aaa-1111"), query: "")
    XCTAssertEqual(Set(t1Entries.map(\.id)), Set(["exec-t1", "shell-t1"]))

    let searchHits = CommandLogEntry.filtered(entries, thread: .all, query: "vite")
    XCTAssertEqual(searchHits.map(\.id), ["pipe-t2"])

    let otherHits = CommandLogEntry.filtered(entries, thread: .unassigned, query: "")
    XCTAssertEqual(otherHits.map(\.id), ["up-legacy"])
  }
}

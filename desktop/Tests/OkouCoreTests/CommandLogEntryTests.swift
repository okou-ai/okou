import Foundation
import XCTest

@testable import OkouCore

final class CommandLogEntryTests: XCTestCase, @unchecked Sendable {
  private func makeTempDir() throws -> URL {
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("okou-command-log-test-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
  }

  @MainActor
  func testActivityWatcherRecoversWhenDirectoryAppearsAndFollowsRotation() async throws {
    let root = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: root) }
    let directory = root.appendingPathComponent("pipe", isDirectory: true)
    let log = directory.appendingPathComponent("activity.jsonl")
    let missing = expectation(description: "No activity yet")
    let initial = expectation(description: "Existing entry on first successful open")
    let rotated = expectation(description: "Replacement log")
    let appended = expectation(description: "New entry after rotation")
    let watcher = RemoteActivityWatcher(url: log) { entries in
      switch entries.map(\.id) {
      case []: missing.fulfill()
      case ["first"]: initial.fulfill()
      case ["second"]: rotated.fulfill()
      case ["third", "second"]: appended.fulfill()
      default: XCTFail("Unexpected activity")
      }
    }
    defer { watcher.stop() }
    watcher.refresh()
    await fulfillment(of: [missing], timeout: 3)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    func record(_ id: String, second: Int) -> Data {
      Data(("{\"id\":\"\(id)\",\"kind\":\"exec\",\"command\":\"pwd\","
        + "\"startedAt\":\"2026-12-10T07:00:0\(second)Z\"}\n").utf8)
    }
    try record("first", second: 1).write(to: log)
    await fulfillment(of: [initial], timeout: 3)
    try record("second", second: 2).write(to: log, options: .atomic)
    await fulfillment(of: [rotated], timeout: 3)
    let handle = try FileHandle(forWritingTo: log)
    defer { try? handle.close() }
    try handle.seekToEnd()
    try handle.write(contentsOf: record("third", second: 3))
    await fulfillment(of: [appended], timeout: 3)
  }

  @MainActor
  func testActivityWatcherRestartsAfterStoppingWithRefreshesPending() async throws {
    let directory = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: directory) }
    let log = directory.appendingPathComponent("activity.jsonl")
    let start = #"{"id":"job","kind":"exec","command":"pwd","status":"running","startedAt":"2026-12-10T07:00:00Z"}"#
    try Data((start + "\n").utf8).write(to: log)
    let finished = expectation(description: "Latest activity after restarting")
    let watcher = RemoteActivityWatcher(url: log) { entries in
      XCTAssertEqual(entries.map(\.id), ["job"])
      XCTAssertEqual(entries.first?.status, .succeeded)
      finished.fulfill()
    }
    defer { watcher.stop() }
    watcher.refresh()
    watcher.refresh()
    watcher.stop()

    let finish = #"{"id":"job","kind":"exec","status":"exited","exitCode":0,"finishedAt":"2026-12-10T07:00:01.500Z"}"#
    let handle = try FileHandle(forWritingTo: log)
    try handle.seekToEnd()
    try handle.write(contentsOf: Data((finish + "\n").utf8))
    try handle.close()
    for _ in 0..<4 { watcher.refresh() }
    await fulfillment(of: [finished], timeout: 3)
  }

  func testRemoteActivityReaderLimitsAfterMergingStartAndFinishRecords() throws {
    let directory = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: directory) }
    let log = directory.appendingPathComponent("activity.jsonl")
    let base = Date(timeIntervalSince1970: 1_700_000_000)
    var lines = (0...100).reversed().map { index in
      let start = base.addingTimeInterval(TimeInterval(index)).ISO8601Format()
      return #"{"id":"\#(index)","kind":"exec","command":"echo \#(index)","status":"running","startedAt":"\#(start)"}"#
    }
    lines.append(#"{"id":"100","kind":"exec","status":"exited","exitCode":0,"finishedAt":"2023-11-14T22:15:00.500Z"}"#)
    try Data(lines.joined(separator: "\n").utf8).write(to: log)
    let entries = RemoteActivityReader.load(from: log)
    XCTAssertEqual(entries.map(\.id), (1...100).reversed().map(String.init))
    XCTAssertEqual(entries.first?.title, "echo 100")
    XCTAssertEqual(entries.first?.status, .succeeded)
    XCTAssertEqual(entries.first?.completedAt, base.addingTimeInterval(100.5))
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

  func testRemoteActivityReaderShowsACancelledTunnelCommandAsFailed() throws {
    let dir = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let lines = [
      #"{"id":"exec-c","kind":"exec","status":"running","command":"sleep 30","cwd":"/Users/ethan","pid":4200,"startedAt":"2026-12-10T07:00:00Z"}"#,
      #"{"id":"exec-c","kind":"exec","status":"cancelled","command":"sleep 30","cwd":"/Users/ethan","pid":4200,"startedAt":"2026-12-10T07:00:00Z","finishedAt":"2026-12-10T07:00:05Z","stdoutTruncated":false,"stderrTruncated":false}"#,
    ]
    let logURL = dir.appendingPathComponent("activity.jsonl")
    try (lines.joined(separator: "\n") + "\n").write(to: logURL, atomically: true, encoding: .utf8)

    let entries = RemoteActivityReader.load(from: logURL, homePath: "/Users/ethan")

    XCTAssertEqual(entries.map(\.id), ["exec-c"])
    XCTAssertEqual(entries[0].status, .failed)
  }

  func testTimelineSortsRemoteEntriesNewestFirstAndAppliesLimit() {
    let t0 = Date(timeIntervalSince1970: 1_765_351_000)
    let older = CommandLogEntry(
      id: "remote-old",
      title: "ls",
      isMonospaceTitle: true,
      status: .succeeded,
      startedAt: t0,
      completedAt: t0.addingTimeInterval(0.1),
      content: .output(text: "", errorText: nil, truncatedPath: nil))
    let newer = CommandLogEntry(
      id: "remote-new",
      title: "go test ./...",
      isMonospaceTitle: true,
      status: .succeeded,
      startedAt: t0.addingTimeInterval(5),
      completedAt: t0.addingTimeInterval(6),
      content: .output(text: "ok\n", errorText: nil, truncatedPath: nil))

    let entries = CommandLogEntry.buildTimeline(
      remoteEntries: [older, newer],
      limit: 1)

    XCTAssertEqual(entries.map(\.id), ["remote-new"])
  }

  func testCompactTitleKeepsTheFullCommandForDetails() {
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
    XCTAssertEqual(multiline.displayCommand, multiline.command)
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

  func testThreadSummariesAndFilteringAcrossRemoteLogs() throws {
    let dir = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let logURL = dir.appendingPathComponent("activity.jsonl")
    let lines = [
      #"{"id":"exec-t1","kind":"exec","status":"exited","reason":"Build preview","command":"swift build","cwd":"/Users/ethan/okou","threadId":"thread-aaa-1111","threadTitle":"Desktop Logs polish","exitCode":0,"startedAt":"2026-12-10T08:02:00Z","finishedAt":"2026-12-10T08:02:03Z","stdout":"ok\n"}"#,
      #"{"id":"exec-t1b","kind":"exec","status":"exited","reason":"List workspaces","command":"ls -la ~/workspaces","cwd":"/Users/ethan","threadId":"thread-aaa-1111","threadTitle":"Desktop Logs polish","exitCode":0,"startedAt":"2026-12-10T08:02:30Z","finishedAt":"2026-12-10T08:02:31Z","stdout":"total 0\n"}"#,
      #"{"id":"pipe-t2","kind":"pipe","status":"running","reason":"Forward Vite","host":"localhost","port":5173,"threadId":"thread-bbb-2222","threadTitle":"Preview server","startedAt":"2026-12-10T08:03:00Z"}"#,
      #"{"id":"up-legacy","kind":"upload","status":"succeeded","reason":"Upload archive","destination":"/tmp/app.zip","bytesTransferred":2048,"startedAt":"2026-12-10T08:01:00Z","finishedAt":"2026-12-10T08:01:02Z"}"#,
    ]
    try (lines.joined(separator: "\n") + "\n").write(to: logURL, atomically: true, encoding: .utf8)

    let remoteEntries = RemoteActivityReader.load(from: logURL, homePath: "/Users/ethan")
    let entries = CommandLogEntry.buildTimeline(remoteEntries: remoteEntries)
    XCTAssertEqual(entries.count, 4)

    let summaries = CommandLogEntry.threadSummaries(from: entries)
    XCTAssertEqual(summaries.map(\.title), ["Preview server", "Desktop Logs polish", "Other"])
    XCTAssertEqual(summaries.map(\.count), [1, 2, 1])
    XCTAssertEqual(summaries[0].runningCount, 1)

    let t1Entries = CommandLogEntry.filtered(
      entries, thread: .thread("thread-aaa-1111"), query: "")
    XCTAssertEqual(Set(t1Entries.map(\.id)), Set(["exec-t1", "exec-t1b"]))

    let searchHits = CommandLogEntry.filtered(entries, thread: .all, query: "vite")
    XCTAssertEqual(searchHits.map(\.id), ["pipe-t2"])

    let otherHits = CommandLogEntry.filtered(entries, thread: .unassigned, query: "")
    XCTAssertEqual(otherHits.map(\.id), ["up-legacy"])
  }
}

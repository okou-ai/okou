import Foundation
import XCTest

@testable import OkouCore

final class AgentDesktopActivityTests: XCTestCase {
  private func makeTempDir() throws -> URL {
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("okou-activity-test-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(
      at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    return AgentDesktopStateReader.canonicalDirectoryURL(dir)
  }

  private func writeSession(
    root: URL,
    sessionId: String,
    endedAt: UInt64? = nil,
    snapshotId: String? = "s1a2b3c4",
    windowId: String? = "w-4210",
    pid: Int32 = 1234,
    appName: String = "Google Chrome",
    title: String = "Inbox"
  ) throws {
    let sessionDir = root
      .appendingPathComponent("sessions", isDirectory: true)
      .appendingPathComponent(sessionId, isDirectory: true)
    try FileManager.default.createDirectory(at: sessionDir, withIntermediateDirectories: true)

    var manifest: [String: Any] = [
      "id": sessionId,
      "name": "okou-run",
      "created_at": 1_793_352_720_000,
    ]
    if let endedAt { manifest["ended_at"] = endedAt }
    let manifestData = try JSONSerialization.data(withJSONObject: manifest)
    try manifestData.write(to: sessionDir.appendingPathComponent("session.json"), options: .atomic)

    if let snapshotId {
      try writeSnapshot(
        in: sessionDir, snapshotId: snapshotId, windowId: windowId, pid: pid, appName: appName,
        title: title)
    }
  }

  private func writeSnapshot(
    in baseDir: URL,
    snapshotId: String,
    windowId: String?,
    pid: Int32,
    appName: String,
    title: String
  ) throws {
    let snapshotDir = baseDir
      .appendingPathComponent("snapshots", isDirectory: true)
      .appendingPathComponent(snapshotId, isDirectory: true)
    try FileManager.default.createDirectory(at: snapshotDir, withIntermediateDirectories: true)
    try snapshotId.write(
      to: baseDir.appendingPathComponent("latest_snapshot_id"), atomically: true, encoding: .utf8)

    var entry: [String: Any] = [
      "pid": pid,
      "source_app": appName,
      "source_window_title": title,
    ]
    if let windowId { entry["source_window_id"] = windowId }
    let wire: [String: Any] = [
      "inner": ["@e1": entry],
      "counter": 1,
    ]
    let wireData = try JSONSerialization.data(withJSONObject: wire)
    try wireData.write(
      to: snapshotDir.appendingPathComponent("refmap.json"), options: .atomic)
  }

  func testStateReaderParsesSessionManifestAndSnapshotTarget() throws {
    let root = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: root) }

    try writeSession(
      root: root, sessionId: "run-active", endedAt: nil, snapshotId: "s111", windowId: "w-9001",
      pid: 555, appName: "Safari", title: "Okou")
    try writeSession(
      root: root, sessionId: "run-ended", endedAt: 1_793_352_799_000, snapshotId: "s222",
      windowId: "w-9002", pid: 556, appName: "Notes", title: "Scratch")

    let states = AgentDesktopStateReader.read(stateRoot: root)
    XCTAssertEqual(states.count, 2)

    let active = try XCTUnwrap(states.first { $0.sessionId == "run-active" })
    XCTAssertNil(active.endedAt)
    XCTAssertEqual(active.latestSnapshotId, "s111")
    XCTAssertEqual(
      active.target,
      AgentDesktopWindowTarget(
        windowNumber: 9001, pid: 555, appName: "Safari", windowTitle: "Okou"))

    let ended = try XCTUnwrap(states.first { $0.sessionId == "run-ended" })
    XCTAssertEqual(ended.endedAt, 1_793_352_799_000)
    XCTAssertEqual(AgentDesktopStateReader.unendedSessionIds(stateRoot: root), ["run-active"])
  }

  func testStateReaderFallsBackToGlobalNamespace() throws {
    let root = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: root) }

    try writeSnapshot(
      in: root, snapshotId: "s999", windowId: "w-77", pid: 400, appName: "Finder",
      title: "Downloads")

    let states = AgentDesktopStateReader.read(stateRoot: root)
    XCTAssertEqual(states.count, 1)
    XCTAssertNil(states[0].sessionId)
    XCTAssertEqual(states[0].target?.windowNumber, 77)
    XCTAssertEqual(states[0].target?.appName, "Finder")
  }

  func testTrackerCompletesOnSessionEndAndExpiresAfterRetention() throws {
    let root = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: root) }

    let start = Date(timeIntervalSince1970: 1_800_000_000)
    var tracker = AgentDesktopActivityTracker(idleTimeout: 30, completionRetention: 2.0)
    tracker.registerShell(sessionId: "sh-1", agentDesktopHome: root, now: start)

    try writeSession(root: root, sessionId: "ad-1", endedAt: nil, windowId: "w-101")
    let active = tracker.poll(now: start.addingTimeInterval(1))
    XCTAssertEqual(active.count, 1)
    XCTAssertEqual(active[0].phase, .active)
    XCTAssertEqual(active[0].target.windowNumber, 101)

    try writeSession(
      root: root, sessionId: "ad-1", endedAt: 1_800_000_005_000, windowId: "w-101")
    let completed = tracker.poll(now: start.addingTimeInterval(5))
    XCTAssertEqual(completed.count, 1)
    XCTAssertEqual(completed[0].phase, .completed)

    let expired = tracker.poll(now: start.addingTimeInterval(7.1))
    XCTAssertTrue(expired.isEmpty)
  }

  func testTrackerCompletesOnSessionRemovedByGC() throws {
    let root = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: root) }

    let start = Date(timeIntervalSince1970: 1_800_000_000)
    var tracker = AgentDesktopActivityTracker(idleTimeout: 30, completionRetention: 2.0)
    tracker.registerShell(sessionId: "sh-1", agentDesktopHome: root, now: start)

    try writeSession(root: root, sessionId: "ad-gc", endedAt: nil, windowId: "w-202")
    XCTAssertEqual(tracker.poll(now: start.addingTimeInterval(1)).first?.phase, .active)

    try FileManager.default.removeItem(
      at: root.appendingPathComponent("sessions/ad-gc", isDirectory: true))
    let afterGC = tracker.poll(now: start.addingTimeInterval(2))
    XCTAssertEqual(afterGC.count, 1)
    XCTAssertEqual(afterGC[0].phase, .completed)
  }

  func testTrackerCompletesAndReportsUnendedSessionsOnShellClose() throws {
    let root = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: root) }

    let start = Date(timeIntervalSince1970: 1_800_000_000)
    var tracker = AgentDesktopActivityTracker(idleTimeout: 30, completionRetention: 2.0)
    tracker.registerShell(sessionId: "sh-1", agentDesktopHome: root, now: start)

    try writeSession(root: root, sessionId: "ad-orphan", endedAt: nil, windowId: "w-303")
    XCTAssertEqual(tracker.poll(now: start.addingTimeInterval(1)).first?.phase, .active)

    let closed = tracker.closeShell(sessionId: "sh-1", now: start.addingTimeInterval(3))
    XCTAssertEqual(closed.agentDesktopHome, root)
    XCTAssertEqual(closed.unendedAgentSessionIds, ["ad-orphan"])
    XCTAssertEqual(tracker.visiblePresentations().first?.phase, .completed)
    XCTAssertTrue(tracker.poll(now: start.addingTimeInterval(5.1)).isEmpty)
  }

  func testTrackerIdleTimeoutHidesAndResumesOnFreshSnapshot() {
    let root = URL(fileURLWithPath: "/tmp/virtual-root", isDirectory: true)
    let start = Date(timeIntervalSince1970: 1_800_000_000)
    var tracker = AgentDesktopActivityTracker(idleTimeout: 20, completionRetention: 2.0)
    tracker.registerShell(sessionId: "sh-1", agentDesktopHome: root, now: start)

    let target = AgentDesktopWindowTarget(
      windowNumber: 404, pid: 88, appName: "Slack", windowTitle: "General")
    let firstState = AgentDesktopSessionState(
      sessionId: "ad-1", endedAt: nil, latestSnapshotId: "s1", target: target,
      lastModified: start)

    XCTAssertEqual(
      tracker.poll(now: start.addingTimeInterval(5), reader: { _ in [firstState] }).count, 1)
    // Past idle timeout without new snapshot or shell activity -> auto-hidden.
    XCTAssertTrue(
      tracker.poll(now: start.addingTimeInterval(25), reader: { _ in [firstState] }).isEmpty)

    // New snapshot arrives -> immediately resumes active preview.
    let secondState = AgentDesktopSessionState(
      sessionId: "ad-1", endedAt: nil, latestSnapshotId: "s2", target: target,
      lastModified: start.addingTimeInterval(30))
    let resumed = tracker.poll(now: start.addingTimeInterval(30), reader: { _ in [secondState] })
    XCTAssertEqual(resumed.count, 1)
    XCTAssertEqual(resumed[0].phase, .active)
  }

  func testTrackerStackOrderingPromoteAndDismiss() {
    let root = URL(fileURLWithPath: "/tmp/virtual-stack", isDirectory: true)
    let start = Date(timeIntervalSince1970: 1_800_000_000)
    var tracker = AgentDesktopActivityTracker()
    tracker.registerShell(sessionId: "sh-1", agentDesktopHome: root, now: start)

    let states = (1...4).map { idx in
      AgentDesktopSessionState(
        sessionId: "ad-\(idx)",
        endedAt: nil,
        latestSnapshotId: "s-\(idx)",
        target: AgentDesktopWindowTarget(
          windowNumber: UInt32(idx), pid: Int32(100 + idx), appName: "App\(idx)", windowTitle: ""),
        lastModified: start.addingTimeInterval(Double(idx)))
    }
    let visible = tracker.poll(now: start.addingTimeInterval(5), reader: { _ in states })
    XCTAssertEqual(visible.count, AgentDesktopActivityTracker.maxVisibleItems)
    XCTAssertEqual(visible[0].agentSessionId, "ad-4")

    tracker.promoteToLead(presentationId: "sh-1:ad-2")
    XCTAssertEqual(tracker.visiblePresentations().first?.agentSessionId, "ad-2")

    tracker.dismiss(presentationId: "sh-1:ad-2")
    XCTAssertFalse(tracker.visiblePresentations().contains { $0.agentSessionId == "ad-2" })

    tracker.dismissAll()
    XCTAssertTrue(tracker.visiblePresentations().isEmpty)
  }

  func testPreferencesNumberAndDefaultBool() throws {
    let dir = try makeTempDir()
    defer { try? FileManager.default.removeItem(at: dir) }

    let prefs = try Preferences(directory: dir)
    XCTAssertTrue(prefs.bool("floatingPreviewEnabled", default: true))
    XCTAssertNil(prefs.number("floatingPreviewWidth"))

    try prefs.set("floatingPreviewEnabled", .bool(false))
    try prefs.set("floatingPreviewWidth", .number(412))

    let reloaded = try Preferences(directory: dir)
    XCTAssertFalse(reloaded.bool("floatingPreviewEnabled", default: true))
    XCTAssertEqual(reloaded.number("floatingPreviewWidth"), 412)
  }
}

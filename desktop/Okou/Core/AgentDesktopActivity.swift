import Darwin
import Foundation

/// Lifecycle signals emitted by `ShellSessions` so host UI can observe
/// `agent-desktop` sessions and clean up orphaned overlays when a shell closes.
public enum ShellSessionLifecycleEvent: Sendable, Equatable {
  case opened(shellSessionId: String, agentDesktopHome: URL)
  case activity(shellSessionId: String)
  case closed(shellSessionId: String, agentDesktopHome: URL, reason: String)
}

/// Native macOS window target extracted from an `agent-desktop` snapshot refmap.
public struct AgentDesktopWindowTarget: Sendable, Equatable {
  public let windowNumber: UInt32
  public let pid: Int32
  public let appName: String
  public let windowTitle: String

  public init(windowNumber: UInt32, pid: Int32, appName: String, windowTitle: String) {
    self.windowNumber = windowNumber
    self.pid = pid
    self.appName = appName
    self.windowTitle = windowTitle
  }
}

/// One live or recently completed `agent-desktop` preview item for the floating PiP stack.
public struct AgentDesktopPresentation: Sendable, Equatable {
  public enum Phase: String, Sendable, Equatable {
    case active
    case completed
  }

  public let id: String
  public let shellSessionId: String
  public let agentSessionId: String?
  public let target: AgentDesktopWindowTarget
  public let phase: Phase
  public let updatedAt: Date

  public init(
    id: String,
    shellSessionId: String,
    agentSessionId: String?,
    target: AgentDesktopWindowTarget,
    phase: Phase,
    updatedAt: Date
  ) {
    self.id = id
    self.shellSessionId = shellSessionId
    self.agentSessionId = agentSessionId
    self.target = target
    self.phase = phase
    self.updatedAt = updatedAt
  }
}

/// Snapshot of one `agent-desktop` namespace (a named session or the global root) on disk.
public struct AgentDesktopSessionState: Sendable, Equatable {
  public let sessionId: String?
  public let endedAt: UInt64?
  public let latestSnapshotId: String?
  public let target: AgentDesktopWindowTarget?
  public let lastModified: Date

  public init(
    sessionId: String?,
    endedAt: UInt64?,
    latestSnapshotId: String?,
    target: AgentDesktopWindowTarget?,
    lastModified: Date
  ) {
    self.sessionId = sessionId
    self.endedAt = endedAt
    self.latestSnapshotId = latestSnapshotId
    self.target = target
    self.lastModified = lastModified
  }
}

/// Pure read-only parser for an `AGENT_DESKTOP_HOME` state directory.
public enum AgentDesktopStateReader {
  private static let maxManifestBytes = 64 * 1024
  private static let maxSnapshotBytes = 4 * 1024 * 1024

  private struct SessionManifest: Decodable {
    let id: String
    let createdAt: UInt64
    let endedAt: UInt64?

    enum CodingKeys: String, CodingKey {
      case id
      case createdAt = "created_at"
      case endedAt = "ended_at"
    }
  }

  private struct RefMapWire: Decodable {
    let inner: [String: RefEntry]
  }

  private struct RefEntry: Decodable {
    let pid: Int32
    let sourceApp: String?
    let sourceWindowId: String?
    let sourceWindowTitle: String?

    enum CodingKeys: String, CodingKey {
      case pid
      case sourceApp = "source_app"
      case sourceWindowId = "source_window_id"
      case sourceWindowTitle = "source_window_title"
    }
  }

  /// Resolves symlinks (such as `/var` -> `/private/var`) so `AGENT_DESKTOP_HOME`
  /// always satisfies `agent-desktop`'s non-symlink state-root check.
  public static func canonicalDirectoryURL(_ url: URL) -> URL {
    guard let resolved = realpath(url.path, nil) else { return url.standardizedFileURL }
    defer { free(resolved) }
    return URL(fileURLWithPath: String(cString: resolved), isDirectory: true)
  }

  /// Parses `agent-desktop`'s macOS window identifier (`"w-<CGWindowID>"`).
  public static func parseWindowNumber(_ rawWindowId: String?) -> UInt32? {
    guard let rawWindowId, rawWindowId.hasPrefix("w-") else { return nil }
    let digits = rawWindowId.dropFirst(2)
    guard !digits.isEmpty, let value = UInt32(digits), value > 0 else { return nil }
    return value
  }

  /// Reads all session manifests and any global-namespace snapshot under `stateRoot`.
  public static func read(stateRoot: URL) -> [AgentDesktopSessionState] {
    let fm = FileManager.default
    var results: [AgentDesktopSessionState] = []

    let sessionsDir = stateRoot.appendingPathComponent("sessions", isDirectory: true)
    if let entries = try? fm.contentsOfDirectory(
      at: sessionsDir, includingPropertiesForKeys: [.isDirectoryKey],
      options: [.skipsHiddenFiles])
    {
      for dir in entries.sorted(by: { $0.lastPathComponent < $1.lastPathComponent }) {
        let manifestURL = dir.appendingPathComponent("session.json")
        guard let data = readBounded(manifestURL, maxBytes: maxManifestBytes),
          let manifest = try? JSONDecoder().decode(SessionManifest.self, from: data)
        else { continue }
        let snapshot = readLatestSnapshot(in: dir)
        let manifestDate = modificationDate(manifestURL) ?? Date.distantPast
        let lastModified = max(manifestDate, snapshot.lastModified)
        results.append(
          AgentDesktopSessionState(
            sessionId: manifest.id,
            endedAt: manifest.endedAt,
            latestSnapshotId: snapshot.snapshotId,
            target: snapshot.target,
            lastModified: lastModified))
      }
    }

    // Fallback when a caller runs `agent-desktop snapshot` without `session start`.
    let globalSnapshot = readLatestSnapshot(in: stateRoot)
    if globalSnapshot.snapshotId != nil || globalSnapshot.target != nil {
      results.append(
        AgentDesktopSessionState(
          sessionId: nil,
          endedAt: nil,
          latestSnapshotId: globalSnapshot.snapshotId,
          target: globalSnapshot.target,
          lastModified: globalSnapshot.lastModified))
    }

    return results
  }

  /// Lists all active (`ended_at == nil`) session IDs under `stateRoot` for orphan cleanup.
  public static func unendedSessionIds(stateRoot: URL) -> [String] {
    read(stateRoot: stateRoot).compactMap { state in
      guard let id = state.sessionId, state.endedAt == nil else { return nil }
      return id
    }
  }

  private static func readLatestSnapshot(in baseDir: URL) -> (
    snapshotId: String?, target: AgentDesktopWindowTarget?, lastModified: Date
  ) {
    let latestURL = baseDir.appendingPathComponent("latest_snapshot_id")
    guard let idData = readBounded(latestURL, maxBytes: 256) else {
      return (nil, nil, Date.distantPast)
    }
    let snapshotId = String(decoding: idData, as: UTF8.self)
      .trimmingCharacters(in: .whitespacesAndNewlines)
    guard !snapshotId.isEmpty,
      !snapshotId.contains("/"), !snapshotId.contains("..")
    else {
      return (nil, nil, Date.distantPast)
    }

    let latestDate = modificationDate(latestURL) ?? Date.distantPast
    let snapshotURL = baseDir
      .appendingPathComponent("snapshots", isDirectory: true)
      .appendingPathComponent(snapshotId, isDirectory: true)
      .appendingPathComponent("refmap.json")
    let snapshotDate = modificationDate(snapshotURL) ?? Date.distantPast
    let lastModified = max(latestDate, snapshotDate)

    guard let data = readBounded(snapshotURL, maxBytes: maxSnapshotBytes),
      let refMap = try? JSONDecoder().decode(RefMapWire.self, from: data)
    else {
      return (snapshotId, nil, lastModified)
    }

    let target = extractTarget(from: refMap)
    return (snapshotId, target, lastModified)
  }

  private static func extractTarget(from refMap: RefMapWire) -> AgentDesktopWindowTarget? {
    // Deterministic ordering across ref keys; prefer entries with a window ID and non-empty app.
    let sortedKeys = refMap.inner.keys.sorted()
    var fallback: AgentDesktopWindowTarget?
    for key in sortedKeys {
      guard let entry = refMap.inner[key],
        let windowNumber = parseWindowNumber(entry.sourceWindowId),
        entry.pid > 0
      else { continue }
      let appName = (entry.sourceApp ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let title = (entry.sourceWindowTitle ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let candidate = AgentDesktopWindowTarget(
        windowNumber: windowNumber, pid: entry.pid, appName: appName, windowTitle: title)
      if !appName.isEmpty { return candidate }
      if fallback == nil { fallback = candidate }
    }
    return fallback
  }

  private static func readBounded(_ url: URL, maxBytes: Int) -> Data? {
    guard let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
      values.isRegularFile == true,
      let size = values.fileSize, size >= 0, size <= maxBytes
    else { return nil }
    return try? Data(contentsOf: url, options: .mappedIfSafe)
  }

  private static func modificationDate(_ url: URL) -> Date? {
    (try? url.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate
  }
}

/// Tracks active and recently completed `agent-desktop` sessions across live Desktop Shells.
/// Combines three completion signals:
/// 1. `session.json` `ended_at != nil` (or session GC after ending)
/// 2. Parent Desktop Shell close / stop / permission rotation
/// 3. Inactivity idle timeout when a caller forgets to close either session
public struct AgentDesktopActivityTracker: Sendable {
  private struct ShellEntry: Sendable {
    let agentDesktopHome: URL
    var lastActivityAt: Date
  }

  private struct TrackedItem: Sendable {
    let id: String
    let shellSessionId: String
    let agentSessionId: String?
    var target: AgentDesktopWindowTarget
    var phase: AgentDesktopPresentation.Phase
    var lastSnapshotId: String?
    var lastStateModified: Date
    var lastActiveAt: Date
    var completedAt: Date?
    var idleHidden: Bool
  }

  public static let defaultIdleTimeout: TimeInterval = 30
  public static let defaultCompletionRetention: TimeInterval = 2.4
  public static let maxVisibleItems = 3

  private var shells: [String: ShellEntry] = [:]
  private var items: [String: TrackedItem] = [:]
  private var dismissedIds: Set<String> = []
  private var leadItemId: String?
  private let idleTimeout: TimeInterval
  private let completionRetention: TimeInterval

  public init(
    idleTimeout: TimeInterval = defaultIdleTimeout,
    completionRetention: TimeInterval = defaultCompletionRetention
  ) {
    self.idleTimeout = idleTimeout
    self.completionRetention = completionRetention
  }

  public var hasLiveShells: Bool { !shells.isEmpty }
  public var hasTrackedItems: Bool { !items.isEmpty }

  public mutating func registerShell(sessionId: String, agentDesktopHome: URL, now: Date) {
    shells[sessionId] = ShellEntry(agentDesktopHome: agentDesktopHome, lastActivityAt: now)
  }

  public mutating func noteShellActivity(sessionId: String, now: Date) {
    guard var shell = shells[sessionId] else { return }
    shell.lastActivityAt = now
    shells[sessionId] = shell
    // Keep already-visible active items in this shell alive while commands run.
    for (id, var item) in items
    where item.shellSessionId == sessionId && item.phase == .active && !item.idleHidden {
      item.lastActiveAt = now
      items[id] = item
    }
  }

  /// Marks any live items belonging to `sessionId` as completed and returns the
  /// state root + any un-ended `agent-desktop` session IDs for orphan overlay cleanup.
  @discardableResult
  public mutating func closeShell(
    sessionId: String,
    now: Date,
    unendedReader: (URL) -> [String] = AgentDesktopStateReader.unendedSessionIds
  ) -> (agentDesktopHome: URL?, unendedAgentSessionIds: [String]) {
    let shell = shells.removeValue(forKey: sessionId)
    let unended = shell.map { unendedReader($0.agentDesktopHome) } ?? []
    for (id, var item) in items where item.shellSessionId == sessionId && item.phase == .active {
      if item.idleHidden {
        items.removeValue(forKey: id)
        dismissedIds.remove(id)
      } else {
        item.phase = .completed
        item.completedAt = now
        items[id] = item
      }
    }
    return (shell?.agentDesktopHome, unended)
  }

  public mutating func dismiss(presentationId: String) {
    dismissedIds.insert(presentationId)
    if leadItemId == presentationId { leadItemId = nil }
  }

  public mutating func dismissAll() {
    for id in items.keys { dismissedIds.insert(id) }
    leadItemId = nil
  }

  public mutating func promoteToLead(presentationId: String) {
    guard items[presentationId] != nil else { return }
    leadItemId = presentationId
  }

  /// Polls all live shell state roots, updates completion / idle states, and
  /// returns the ordered visible presentations (lead card first).
  @discardableResult
  public mutating func poll(
    now: Date,
    reader: (URL) -> [AgentDesktopSessionState] = AgentDesktopStateReader.read
  ) -> [AgentDesktopPresentation] {
    for (shellId, shell) in shells {
      let states = reader(shell.agentDesktopHome)
      var seenIds: Set<String> = []

      for state in states {
        let id = Self.presentationId(shellSessionId: shellId, agentSessionId: state.sessionId)
        seenIds.insert(id)

        if state.endedAt != nil {
          if var existing = items[id], existing.phase == .active {
            if existing.idleHidden {
              items.removeValue(forKey: id)
              dismissedIds.remove(id)
            } else {
              existing.phase = .completed
              existing.completedAt = now
              items[id] = existing
            }
          }
          continue
        }

        guard let target = state.target else { continue }
        if var existing = items[id] {
          let stateChanged =
            existing.lastSnapshotId != state.latestSnapshotId
            || state.lastModified > existing.lastStateModified
            || existing.target != target
          existing.target = target
          existing.lastSnapshotId = state.latestSnapshotId
          if state.lastModified > existing.lastStateModified {
            existing.lastStateModified = state.lastModified
          }
          if stateChanged {
            existing.phase = .active
            existing.completedAt = nil
            existing.idleHidden = false
            existing.lastActiveAt = now
          } else if existing.phase == .active && !existing.idleHidden {
            let latestActivity = max(existing.lastActiveAt, existing.lastStateModified)
            if now.timeIntervalSince(latestActivity) >= idleTimeout {
              existing.idleHidden = true
            }
          }
          items[id] = existing
        } else {
          let initialActivity =
            state.lastModified == .distantPast ? now : max(state.lastModified, shell.lastActivityAt)
          let isStale = now.timeIntervalSince(initialActivity) >= idleTimeout
          items[id] = TrackedItem(
            id: id,
            shellSessionId: shellId,
            agentSessionId: state.sessionId,
            target: target,
            phase: .active,
            lastSnapshotId: state.latestSnapshotId,
            lastStateModified: state.lastModified,
            lastActiveAt: initialActivity,
            completedAt: nil,
            idleHidden: isStale)
        }
      }

      // If a named agent-desktop session directory disappeared (e.g. `session end && session gc`),
      // transition its active preview into the completion state.
      for (id, var item) in items
      where item.shellSessionId == shellId && item.phase == .active && !seenIds.contains(id) {
        if item.idleHidden {
          items.removeValue(forKey: id)
          dismissedIds.remove(id)
        } else {
          item.phase = .completed
          item.completedAt = now
          items[id] = item
        }
      }
    }

    // Expire completed previews once their completion checkmark window finishes.
    let expiredIds = items.values.compactMap { item -> String? in
      guard item.phase == .completed, let completedAt = item.completedAt else { return nil }
      return now.timeIntervalSince(completedAt) >= completionRetention ? item.id : nil
    }
    for id in expiredIds {
      items.removeValue(forKey: id)
      dismissedIds.remove(id)
      if leadItemId == id { leadItemId = nil }
    }

    return visiblePresentations()
  }

  public func visiblePresentations() -> [AgentDesktopPresentation] {
    let visible = items.values.filter { item in
      !item.idleHidden && !dismissedIds.contains(item.id)
    }
    let sorted = visible.sorted { lhs, rhs in
      if lhs.id == leadItemId { return true }
      if rhs.id == leadItemId { return false }
      if lhs.phase != rhs.phase { return lhs.phase == .active }
      if lhs.lastActiveAt != rhs.lastActiveAt { return lhs.lastActiveAt > rhs.lastActiveAt }
      return lhs.id < rhs.id
    }
    return sorted.prefix(Self.maxVisibleItems).map { item in
      AgentDesktopPresentation(
        id: item.id,
        shellSessionId: item.shellSessionId,
        agentSessionId: item.agentSessionId,
        target: item.target,
        phase: item.phase,
        updatedAt: item.lastActiveAt)
    }
  }

  public static func presentationId(shellSessionId: String, agentSessionId: String?) -> String {
    "\(shellSessionId):\(agentSessionId ?? "global")"
  }
}

import CoreServices
import Foundation

public struct WorkspaceFileSearchItem: Equatable, Sendable {
  public let path: String
  public let kind: String  // "file" or "directory"

  public var jsonValue: JSONValue {
    .object([
      "path": .string(path),
      "kind": .string(kind),
    ])
  }
}

public struct WorkspaceFileSearchResult: Equatable, Sendable {
  public let items: [WorkspaceFileSearchItem]
  public let truncated: Bool

  public var jsonValue: JSONValue {
    .object([
      "items": .array(items.map(\.jsonValue)),
      "truncated": .bool(truncated),
    ])
  }
}

private final class DirectoryWatcherBox: @unchecked Sendable {
  private let lock = NSLock()
  private let queue: DispatchQueue
  private var stream: FSEventStreamRef?
  private let onDirty: @Sendable () -> Void

  init(path: String, onDirty: @escaping @Sendable () -> Void) {
    self.queue = DispatchQueue(label: "ai.okou.desktop.workspace-file-watch")
    self.onDirty = onDirty

    var context = FSEventStreamContext(
      version: 0,
      info: Unmanaged.passUnretained(self).toOpaque(),
      retain: nil,
      release: nil,
      copyDescription: nil
    )
    let callback: FSEventStreamCallback = { _, info, _, _, _, _ in
      guard let info else { return }
      let box = Unmanaged<DirectoryWatcherBox>.fromOpaque(info).takeUnretainedValue()
      box.onDirty()
    }
    let flags = FSEventStreamCreateFlags(
      kFSEventStreamCreateFlagUseCFTypes | kFSEventStreamCreateFlagNoDefer
    )
    if let stream = FSEventStreamCreate(
      kCFAllocatorDefault,
      callback,
      &context,
      [path as CFString] as CFArray,
      FSEventStreamEventId(kFSEventStreamEventIdSinceNow),
      0.5,
      flags
    ) {
      FSEventStreamSetDispatchQueue(stream, queue)
      FSEventStreamStart(stream)
      self.stream = stream
    }
  }

  func stop() {
    lock.lock()
    let activeStream = stream
    stream = nil
    lock.unlock()
    guard let activeStream else { return }
    FSEventStreamStop(activeStream)
    FSEventStreamInvalidate(activeStream)
    FSEventStreamRelease(activeStream)
  }

  deinit {
    stop()
  }
}

/// VS Code-inspired lazy workspace file & directory index backed by bundled `rg --files`,
/// bounded in-memory LRU cache, and FSEvents invalidation.
public actor WorkspaceFileIndex {
  private struct CachedEntry {
    var items: [WorkspaceFileSearchItem]
    var truncated: Bool
    var dirty: Bool
    var lastAccessedAt: ContinuousClock.Instant
    var watcher: DirectoryWatcherBox?
    var refreshTask: Task<Void, Never>?
  }

  public static let defaultMaxFiles = 100_000
  public static let defaultMaxCachedWorkspaces = 5

  private let maxFiles: Int
  private let maxCachedWorkspaces: Int
  private let ripgrepExecutable: String?
  private var cache: [String: CachedEntry] = [:]

  public init(
    maxFiles: Int = WorkspaceFileIndex.defaultMaxFiles,
    maxCachedWorkspaces: Int = WorkspaceFileIndex.defaultMaxCachedWorkspaces,
    ripgrepExecutable: String? = nil
  ) {
    self.maxFiles = maxFiles
    self.maxCachedWorkspaces = maxCachedWorkspaces
    self.ripgrepExecutable = ripgrepExecutable
  }

  public func search(
    workspacePath: String,
    query: String,
    limit: Int = 30
  ) async -> WorkspaceFileSearchResult {
    let normalized = URL(fileURLWithPath: workspacePath).standardizedFileURL.path
    let clampedLimit = max(1, min(limit, 100))

    if var existing = cache[normalized] {
      existing.lastAccessedAt = .now
      let needsRefresh = existing.dirty && existing.refreshTask == nil
      if needsRefresh {
        existing.refreshTask = Task {
          await self.rebuild(path: normalized)
        }
      }
      cache[normalized] = existing
      return Self.rank(items: existing.items, truncated: existing.truncated, query: query, limit: clampedLimit)
    }

    let built = await Self.scanWorkspace(
      path: normalized,
      maxFiles: maxFiles,
      ripgrepOverride: ripgrepExecutable
    )
    let watcher = DirectoryWatcherBox(path: normalized) { [weak self] in
      Task { await self?.markDirty(path: normalized) }
    }
    cache[normalized] = CachedEntry(
      items: built.items,
      truncated: built.truncated,
      dirty: false,
      lastAccessedAt: .now,
      watcher: watcher,
      refreshTask: nil
    )
    evictIfNeeded(keeping: normalized)
    return Self.rank(items: built.items, truncated: built.truncated, query: query, limit: clampedLimit)
  }

  public func invalidate(workspacePath: String) {
    let normalized = URL(fileURLWithPath: workspacePath).standardizedFileURL.path
    markDirty(path: normalized)
  }

  public func stopAll() {
    for entry in cache.values {
      entry.refreshTask?.cancel()
      entry.watcher?.stop()
    }
    cache.removeAll()
  }

  private func markDirty(path: String) {
    guard var entry = cache[path] else { return }
    entry.dirty = true
    cache[path] = entry
  }

  private func rebuild(path: String) async {
    let built = await Self.scanWorkspace(
      path: path,
      maxFiles: maxFiles,
      ripgrepOverride: ripgrepExecutable
    )
    guard var entry = cache[path] else { return }
    entry.items = built.items
    entry.truncated = built.truncated
    entry.dirty = false
    entry.refreshTask = nil
    cache[path] = entry
  }

  private func evictIfNeeded(keeping activePath: String) {
    while cache.count > maxCachedWorkspaces {
      guard
        let victim = cache
          .filter({ $0.key != activePath })
          .min(by: { $0.value.lastAccessedAt < $1.value.lastAccessedAt })
      else {
        break
      }
      victim.value.refreshTask?.cancel()
      victim.value.watcher?.stop()
      cache.removeValue(forKey: victim.key)
    }
  }

  private static func resolveRipgrepPath(override: String?) -> String? {
    let fm = FileManager.default
    if let override, fm.isExecutableFile(atPath: override) {
      return override
    }
    let bundled = Bundle.main.bundleURL
      .appendingPathComponent("Contents/Helpers/rg").path
    if fm.isExecutableFile(atPath: bundled) {
      return bundled
    }
    for candidate in ["/opt/homebrew/bin/rg", "/usr/local/bin/rg", "/usr/bin/rg"] {
      if fm.isExecutableFile(atPath: candidate) {
        return candidate
      }
    }
    return nil
  }

  private static func scanWorkspace(
    path: String,
    maxFiles: Int,
    ripgrepOverride: String?
  ) async -> (items: [WorkspaceFileSearchItem], truncated: Bool) {
    await Task.detached(priority: .userInitiated) {
      if let rg = resolveRipgrepPath(override: ripgrepOverride) {
        return scanWithRipgrep(rgPath: rg, workspacePath: path, maxFiles: maxFiles)
      }
      return scanWithFileManagerFallback(workspacePath: path, maxFiles: maxFiles)
    }.value
  }

  private static func scanWithRipgrep(
    rgPath: String,
    workspacePath: String,
    maxFiles: Int
  ) -> (items: [WorkspaceFileSearchItem], truncated: Bool) {
    let process = Process()
    process.executableURL = URL(fileURLWithPath: rgPath)
    process.currentDirectoryURL = URL(fileURLWithPath: workspacePath)
    process.arguments = [
      "--files",
      "--color=never",
      "--glob", "!.git",
      "--glob", "!.git/**",
    ]
    let pipe = Pipe()
    process.standardOutput = pipe
    process.standardError = FileHandle.nullDevice

    do {
      try process.run()
    } catch {
      return scanWithFileManagerFallback(workspacePath: workspacePath, maxFiles: maxFiles)
    }

    let handle = pipe.fileHandleForReading
    var files: [String] = []
    files.reserveCapacity(min(maxFiles, 4096))
    var truncated = false
    var remainder = Data()

    while true {
      let chunk = handle.availableData
      if chunk.isEmpty { break }
      remainder.append(chunk)
      while let newline = remainder.firstIndex(of: 0x0A) {
        let lineData = remainder.subdata(in: remainder.startIndex..<newline)
        remainder.removeSubrange(remainder.startIndex...newline)
        guard var line = String(data: lineData, encoding: .utf8) else { continue }
        if line.hasSuffix("\r") { line.removeLast() }
        if line.hasPrefix("./") { line.removeFirst(2) }
        guard !line.isEmpty else { continue }
        files.append(line)
        if files.count >= maxFiles {
          truncated = true
          process.terminate()
          break
        }
      }
      if truncated { break }
    }
    if !truncated && !remainder.isEmpty, var tail = String(data: remainder, encoding: .utf8) {
      if tail.hasSuffix("\r") { tail.removeLast() }
      if tail.hasPrefix("./") { tail.removeFirst(2) }
      if !tail.isEmpty {
        files.append(tail)
      }
    }
    process.waitUntilExit()
    return (buildItems(fromFiles: files), truncated)
  }

  private static func scanWithFileManagerFallback(
    workspacePath: String,
    maxFiles: Int
  ) -> (items: [WorkspaceFileSearchItem], truncated: Bool) {
    let rootURL = URL(fileURLWithPath: workspacePath).standardizedFileURL
    let skipped = Set([".git", "node_modules", ".next", "dist", "build", "target", ".turbo"])
    let fm = FileManager.default
    guard
      let enumerator = fm.enumerator(
        at: rootURL,
        includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey],
        options: [.skipsPackageDescendants]
      )
    else {
      return ([], false)
    }
    var files: [String] = []
    var truncated = false
    let prefix = rootURL.path.hasSuffix("/") ? rootURL.path : rootURL.path + "/"
    while let url = enumerator.nextObject() as? URL {
      let name = url.lastPathComponent
      if skipped.contains(name) {
        enumerator.skipDescendants()
        continue
      }
      let values = try? url.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
      if values?.isSymbolicLink == true {
        enumerator.skipDescendants()
        continue
      }
      if values?.isDirectory == true { continue }
      let full = url.standardizedFileURL.path
      if full.hasPrefix(prefix) {
        files.append(String(full.dropFirst(prefix.count)))
        if files.count >= maxFiles {
          truncated = true
          break
        }
      }
    }
    return (buildItems(fromFiles: files), truncated)
  }

  private static func buildItems(fromFiles files: [String]) -> [WorkspaceFileSearchItem] {
    var directories = Set<String>()
    var items: [WorkspaceFileSearchItem] = []
    items.reserveCapacity(files.count + min(files.count / 4, 8192))
    for file in files {
      items.append(WorkspaceFileSearchItem(path: file, kind: "file"))
      var cursor = file
      while let slash = cursor.lastIndex(of: "/") {
        let dir = String(cursor[..<slash])
        if dir.isEmpty || !directories.insert(dir).inserted {
          break
        }
        cursor = dir
      }
    }
    for dir in directories {
      items.append(WorkspaceFileSearchItem(path: dir, kind: "directory"))
    }
    items.sort {
      let lhsDepth = $0.path.filter { $0 == "/" }.count
      let rhsDepth = $1.path.filter { $0 == "/" }.count
      if lhsDepth != rhsDepth { return lhsDepth < rhsDepth }
      return $0.path < $1.path
    }
    return items
  }

  private static func rank(
    items: [WorkspaceFileSearchItem],
    truncated: Bool,
    query rawQuery: String,
    limit: Int
  ) -> WorkspaceFileSearchResult {
    let needle = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    if needle.isEmpty {
      return WorkspaceFileSearchResult(items: Array(items.prefix(limit)), truncated: truncated)
    }

    var scored: [(item: WorkspaceFileSearchItem, score: Int)] = []
    scored.reserveCapacity(min(items.count, 512))

    for item in items {
      guard let score = fuzzyScore(path: item.path, needle: needle) else { continue }
      scored.append((item, score))
    }

    scored.sort { left, right in
      if left.score != right.score { return left.score > right.score }
      if left.item.path.count != right.item.path.count {
        return left.item.path.count < right.item.path.count
      }
      return left.item.path < right.item.path
    }

    return WorkspaceFileSearchResult(
      items: scored.prefix(limit).map(\.item),
      truncated: truncated
    )
  }

  private static func fuzzyScore(path: String, needle: String) -> Int? {
    let lowerPath = path.lowercased()
    let baseName = lowerPath.split(separator: "/").last.map(String.init) ?? lowerPath

    if baseName == needle { return 10_000 }
    if baseName.hasPrefix(needle) { return 8_000 - baseName.count }
    if lowerPath.hasPrefix(needle) { return 7_000 - lowerPath.count }
    if let range = baseName.range(of: needle) {
      let offset = baseName.distance(from: baseName.startIndex, to: range.lowerBound)
      return 6_000 - offset * 10 - baseName.count
    }
    if let range = lowerPath.range(of: needle) {
      let offset = lowerPath.distance(from: lowerPath.startIndex, to: range.lowerBound)
      return 4_000 - offset * 2 - lowerPath.count
    }

    // Subsequence fuzzy match across path segments.
    var score = 1_000
    var pathIndex = lowerPath.startIndex
    var consecutive = 0
    for char in needle {
      guard let found = lowerPath[pathIndex...].firstIndex(of: char) else {
        return nil
      }
      if found == pathIndex {
        consecutive += 1
        score += 20 + consecutive * 10
      } else {
        consecutive = 0
        if found == lowerPath.startIndex {
          score += 30
        } else {
          let prev = lowerPath[lowerPath.index(before: found)]
          if prev == "/" || prev == "-" || prev == "_" || prev == "." {
            score += 25
          }
        }
      }
      pathIndex = lowerPath.index(after: found)
    }
    return score - lowerPath.count
  }
}

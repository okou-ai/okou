import CoreServices
import Foundation

public struct CommandLogDetailRow: Identifiable, Equatable, Sendable {
  public let id: String
  public let label: String
  public let value: String

  public init(id: String? = nil, label: String, value: String) {
    self.id = id ?? "\(label):\(value)"
    self.label = label
    self.value = value
  }
}

public enum LogsThreadFilter: Equatable, Hashable, Sendable {
  case all
  case thread(String)
  case unassigned
}

public struct LogsThreadSummary: Identifiable, Equatable, Sendable {
  public let filter: LogsThreadFilter
  public let title: String
  public let count: Int
  public let runningCount: Int
  public let failedCount: Int

  public var id: String {
    switch filter {
    case .all: return "__all__"
    case .thread(let threadId): return "thread:\(threadId)"
    case .unassigned: return "__unassigned__"
    }
  }
}

public struct CommandLogEntry: Identifiable, Equatable, Sendable {
  public enum Status: String, Equatable, Sendable {
    case running
    case succeeded
    case failed
  }

  public enum EntryKind: String, Equatable, Sendable {
    case exec
    case shell
    case upload
    case download
    case pipe
    case desktop

    public var label: String {
      switch self {
      case .exec: return "Exec"
      case .shell: return "Shell"
      case .upload: return "Upload"
      case .download: return "Download"
      case .pipe: return "Pipe"
      case .desktop: return "Desktop"
      }
    }
  }

  public enum Content: Equatable, Sendable {
    case output(text: String, errorText: String?, truncatedPath: String?)
    case details([CommandLogDetailRow])
  }

  public let id: String
  public let title: String
  public let command: String?
  public let entryKind: EntryKind
  public let isMonospaceTitle: Bool
  public let status: Status
  public let startedAt: Date
  public let completedAt: Date?
  public let workingDirectory: String?
  public let targetLocation: String?
  public let exitCode: Int?
  public let threadId: String?
  public let threadTitle: String?
  public let content: Content
  public let stoppablePID: Int32?

  public init(
    id: String,
    title: String,
    command: String? = nil,
    entryKind: EntryKind = .exec,
    isMonospaceTitle: Bool,
    status: Status,
    startedAt: Date,
    completedAt: Date? = nil,
    workingDirectory: String? = nil,
    targetLocation: String? = nil,
    exitCode: Int? = nil,
    threadId: String? = nil,
    threadTitle: String? = nil,
    content: Content,
    stoppablePID: Int32? = nil
  ) {
    self.id = id
    self.title = title
    self.command = command
    self.entryKind = entryKind
    self.isMonospaceTitle = isMonospaceTitle
    self.status = status
    self.startedAt = startedAt
    self.completedAt = completedAt
    self.workingDirectory = workingDirectory
    self.targetLocation = targetLocation
    self.exitCode = exitCode
    self.threadId = Self.normalizedOptional(threadId)
    self.threadTitle = Self.normalizedOptional(threadTitle)
    self.content = content
    self.stoppablePID = stoppablePID
  }

  private static func normalizedOptional(_ value: String?) -> String? {
    guard let trimmed = value?.trimmingCharacters(in: .whitespacesAndNewlines),
      !trimmed.isEmpty
    else { return nil }
    return trimmed
  }

  public var displayLocation: String? {
    targetLocation ?? workingDirectory
  }

  public var displayThreadLabel: String? {
    if let threadTitle { return threadTitle }
    if let threadId {
      return "Thread \(String(threadId.prefix(8)))"
    }
    return nil
  }

  public static func threadSummaries(from entries: [CommandLogEntry]) -> [LogsThreadSummary] {
    var order: [String] = []
    var titles: [String: String] = [:]
    var counts: [String: Int] = [:]
    var runningCounts: [String: Int] = [:]
    var failedCounts: [String: Int] = [:]
    var unassignedCount = 0
    var unassignedRunning = 0
    var unassignedFailed = 0

    for entry in entries {
      if let threadId = entry.threadId {
        if counts[threadId] == nil { order.append(threadId) }
        counts[threadId, default: 0] += 1
        if entry.status == .running { runningCounts[threadId, default: 0] += 1 }
        if entry.status == .failed { failedCounts[threadId, default: 0] += 1 }
        if titles[threadId] == nil, let title = entry.threadTitle {
          titles[threadId] = title
        }
      } else {
        unassignedCount += 1
        if entry.status == .running { unassignedRunning += 1 }
        if entry.status == .failed { unassignedFailed += 1 }
      }
    }

    var summaries = order.map { threadId in
      LogsThreadSummary(
        filter: .thread(threadId),
        title: titles[threadId] ?? "Thread \(String(threadId.prefix(8)))",
        count: counts[threadId] ?? 0,
        runningCount: runningCounts[threadId] ?? 0,
        failedCount: failedCounts[threadId] ?? 0)
    }
    if unassignedCount > 0 && !order.isEmpty {
      summaries.append(
        LogsThreadSummary(
          filter: .unassigned,
          title: "Other",
          count: unassignedCount,
          runningCount: unassignedRunning,
          failedCount: unassignedFailed))
    }
    return summaries
  }

  public static func filtered(
    _ entries: [CommandLogEntry],
    thread: LogsThreadFilter,
    query: String
  ) -> [CommandLogEntry] {
    let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
    return entries.filter { entry in
      switch thread {
      case .all:
        break
      case .thread(let targetId):
        guard entry.threadId == targetId else { return false }
      case .unassigned:
        guard entry.threadId == nil else { return false }
      }
      guard !trimmed.isEmpty else { return true }
      let fields: [String?] = [
        entry.compactTitle,
        entry.command,
        entry.entryKind.label,
        entry.displayThreadLabel,
        entry.displayLocation,
      ]
      return fields.contains { value in
        guard let value else { return false }
        return value.localizedCaseInsensitiveContains(trimmed)
      }
    }
  }

  public var compactTitle: String {
    title
      .split(whereSeparator: \.isWhitespace)
      .joined(separator: " ")
  }

  public var displayCommand: String? {
    if let command, !command.isEmpty { return command }
    return isMonospaceTitle ? title : nil
  }

  public var commandLineCount: Int {
    let source = (displayCommand ?? title).trimmingCharacters(in: .newlines)
    guard !source.isEmpty else { return 0 }
    return source.components(separatedBy: .newlines).count
  }

  public var canExpandCommand: Bool {
    guard let source = displayCommand else { return false }
    return commandLineCount > 2 || source.count > 140
  }

  public var shouldShowCommandSection: Bool {
    guard let source = displayCommand, !source.isEmpty else { return false }
    return !isMonospaceTitle || canExpandCommand
  }

  public var copyableText: String {
    switch content {
    case .output(let text, let errorText, _):
      let parts = [text, errorText].compactMap { part -> String? in
        guard let part, !part.isEmpty else { return nil }
        return part
      }
      if parts.isEmpty { return title }
      return parts.joined(separator: "\n")
    case .details(let rows):
      if rows.isEmpty { return title }
      return rows.map { row in
        row.value.isEmpty ? row.label : "\(row.label): \(row.value)"
      }.joined(separator: "\n")
    }
  }

  public func durationText(now: Date = Date()) -> String? {
    let end = completedAt ?? (status == .running ? now : nil)
    guard let end else { return nil }
    let elapsed = max(0, end.timeIntervalSince(startedAt))
    if elapsed < 1 {
      let ms = Int((elapsed * 1000).rounded())
      return ms < 10 ? "<0.01s" : String(format: "%.2fs", elapsed)
    }
    if elapsed < 60 {
      return String(format: "%.1fs", elapsed)
    }
    let totalSeconds = Int(elapsed.rounded())
    let minutes = totalSeconds / 60
    let seconds = totalSeconds % 60
    return "\(minutes)m \(seconds)s"
  }

  public static func buildTimeline(
    commands: [CommandLog],
    remoteEntries: [CommandLogEntry] = [],
    homePath: String = FileManager.default.homeDirectoryForCurrentUser.standardizedFileURL.path,
    limit: Int = 100
  ) -> [CommandLogEntry] {
    var runtimeEntries: [CommandLogEntry] = []
    var sessionIndexById: [String: Int] = [:]

    // Process oldest-first so cursor-only shell observation polls merge cleanly
    // into the command they are observing.
    for command in commands.reversed() {
      if isInternalCommand(command) { continue }

      if command.kind == ComputerUseCommandClaim.Command.Kind.shellCmd.rawValue,
        isObservationOnlyShellCommand(command)
      {
        if let sessionId = shellSessionId(for: command),
          let existingIndex = sessionIndexById[sessionId]
        {
          runtimeEntries[existingIndex] = mergeObservation(
            runtimeEntries[existingIndex], observation: command, homePath: homePath)
        }
        continue
      }

      guard let entry = makeEntry(from: command, homePath: homePath) else { continue }
      let index = runtimeEntries.count
      runtimeEntries.append(entry)
      if command.kind == ComputerUseCommandClaim.Command.Kind.shellCmd.rawValue,
        let sessionId = shellSessionId(for: command)
      {
        sessionIndexById[sessionId] = index
      }
    }

    var mergedById: [String: CommandLogEntry] = [:]
    var order: [String] = []
    for entry in runtimeEntries + remoteEntries {
      if mergedById[entry.id] == nil { order.append(entry.id) }
      mergedById[entry.id] = entry
    }

    let merged = order.compactMap { mergedById[$0] }.sorted { lhs, rhs in
      if lhs.startedAt != rhs.startedAt { return lhs.startedAt > rhs.startedAt }
      return lhs.id > rhs.id
    }
    return Array(merged.prefix(limit))
  }

  private static func isInternalCommand(_ command: CommandLog) -> Bool {
    if command.kind == ComputerUseCommandClaim.Command.Kind.shellCmd.rawValue,
      let script = command.payload["command"].string
    {
      if script.contains("okou-pipe-host-ready-")
        || (script.contains("pipe-host") && script.contains("--daemonize"))
      {
        return true
      }
    }
    if command.kind == ComputerUseCommandClaim.Command.Kind.shellList.rawValue
      || command.kind == ComputerUseCommandClaim.Command.Kind.shellStatus.rawValue
    {
      return command.status != "failed"
    }
    return false
  }

  private static func isObservationOnlyShellCommand(_ command: CommandLog) -> Bool {
    command.payload["command"].string == nil
      && command.payload["input"].string == nil
      && command.payload["key"].string == nil
  }

  private static func shellSessionId(for command: CommandLog) -> String? {
    command.payload["sessionId"].string
      ?? command.response?["result"]["session"]["id"].string
  }

  private static func mergeObservation(
    _ entry: CommandLogEntry,
    observation: CommandLog,
    homePath: String
  ) -> CommandLogEntry {
    let chunk = decodedShellOutput(from: observation.response)
    let errorMessage = errorText(from: observation.response)
    let nextStatus = resolveShellStatus(from: observation, fallback: entry.status)
    let nextCwd =
      observation.response?["result"]["session"]["cwd"].string
      .map { TerminalOutputFormatter.abbreviateHome($0, homePath: homePath) }
      ?? entry.workingDirectory

    let nextContent: Content
    switch entry.content {
    case .output(let existingText, let existingError, let truncatedPath):
      let combinedText: String
      if existingText.isEmpty {
        combinedText = chunk
      } else if chunk.isEmpty {
        combinedText = existingText
      } else {
        combinedText = existingText + chunk
      }
      nextContent = .output(
        text: combinedText,
        errorText: errorMessage ?? existingError,
        truncatedPath: truncatedPath)
    case .details:
      nextContent = entry.content
    }

    let nextExitCode =
      observation.response?["result"]["session"]["exitCode"].number.map { Int($0) }
      ?? observation.response?["result"]["session"]["shellExitCode"].number.map { Int($0) }
      ?? entry.exitCode

    return CommandLogEntry(
      id: entry.id,
      title: entry.title,
      command: entry.command,
      entryKind: entry.entryKind,
      isMonospaceTitle: entry.isMonospaceTitle,
      status: nextStatus,
      startedAt: entry.startedAt,
      completedAt: observation.completedAt ?? entry.completedAt,
      workingDirectory: nextCwd,
      targetLocation: nextCwd ?? entry.targetLocation,
      exitCode: nextExitCode,
      threadId: entry.threadId ?? observation.threadId,
      threadTitle: entry.threadTitle ?? observation.threadTitle,
      content: nextContent,
      stoppablePID: entry.stoppablePID)
  }

  private static func makeEntry(from command: CommandLog, homePath: String) -> CommandLogEntry? {
    let kind = command.kind
    if kind == ComputerUseCommandClaim.Command.Kind.shellCmd.rawValue {
      let title: String
      let isMonospace: Bool
      if let cmd = command.payload["command"].string?.trimmingCharacters(in: .whitespacesAndNewlines),
        !cmd.isEmpty
      {
        title = cmd
        isMonospace = true
      } else if let input = command.payload["input"].string {
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        title = trimmed.isEmpty ? "Send input" : trimmed
        isMonospace = !trimmed.isEmpty
      } else if let key = command.payload["key"].string, !key.isEmpty {
        title = "Press \(key)"
        isMonospace = false
      } else {
        return nil
      }

      let cwdRaw =
        command.response?["result"]["session"]["cwd"].string
        ?? command.payload["cwd"].string
      let cwd = cwdRaw.map { TerminalOutputFormatter.abbreviateHome($0, homePath: homePath) }
      let output = decodedShellOutput(from: command.response)
      let error = errorText(from: command.response)
      let status = resolveShellStatus(from: command, fallback: .running)
      let exitCode =
        command.response?["result"]["session"]["exitCode"].number.map { Int($0) }
        ?? command.response?["result"]["session"]["shellExitCode"].number.map { Int($0) }
      return CommandLogEntry(
        id: command.id,
        title: title,
        entryKind: .shell,
        isMonospaceTitle: isMonospace,
        status: status,
        startedAt: command.startedAt,
        completedAt: command.completedAt,
        workingDirectory: cwd,
        targetLocation: cwd,
        exitCode: exitCode,
        threadId: command.threadId,
        threadTitle: command.threadTitle,
        content: .output(text: output, errorText: error, truncatedPath: nil))
    }

    if kind == ComputerUseCommandClaim.Command.Kind.shellClose.rawValue {
      let title =
        command.payload["all"].bool == true ? "Close shell sessions" : "Close shell session"
      let error = errorText(from: command.response)
      let status = resolveStatus(from: command)
      let cwd = command.response?["result"]["session"]["cwd"].string
        .map { TerminalOutputFormatter.abbreviateHome($0, homePath: homePath) }
      if let error {
        return CommandLogEntry(
          id: command.id,
          title: title,
          entryKind: .shell,
          isMonospaceTitle: false,
          status: status,
          startedAt: command.startedAt,
          completedAt: command.completedAt,
          workingDirectory: cwd,
          targetLocation: cwd,
          threadId: command.threadId,
          threadTitle: command.threadTitle,
          content: .output(text: "", errorText: error, truncatedPath: nil))
      }
      var rows: [CommandLogDetailRow] = []
      if let cwd { rows.append(CommandLogDetailRow(label: "Folder", value: cwd)) }
      rows.append(CommandLogDetailRow(label: "Status", value: status == .running ? "Closing" : "Closed"))
      return CommandLogEntry(
        id: command.id,
        title: title,
        entryKind: .shell,
        isMonospaceTitle: false,
        status: status,
        startedAt: command.startedAt,
        completedAt: command.completedAt,
        workingDirectory: cwd,
        targetLocation: cwd,
        threadId: command.threadId,
        threadTitle: command.threadTitle,
        content: .details(rows))
    }

    if kind == ComputerUseCommandClaim.Command.Kind.directoriesList.rawValue {
      let rawPath =
        command.response?["result"]["path"].string
        ?? command.payload["path"].string
        ?? "~"
      let displayPath = TerminalOutputFormatter.abbreviateHome(rawPath, homePath: homePath)
      let status = resolveStatus(from: command)
      if let error = errorText(from: command.response) {
        return CommandLogEntry(
          id: command.id,
          title: "List \(displayPath)",
          entryKind: .desktop,
          isMonospaceTitle: false,
          status: status,
          startedAt: command.startedAt,
          completedAt: command.completedAt,
          workingDirectory: displayPath,
          targetLocation: displayPath,
          threadId: command.threadId,
          threadTitle: command.threadTitle,
          content: .output(text: "", errorText: error, truncatedPath: nil))
      }
      let directories = command.response?["result"]["directories"].array ?? []
      var rows = directories.compactMap { item -> CommandLogDetailRow? in
        guard let name = item["name"].string else { return nil }
        return CommandLogDetailRow(label: name, value: "")
      }
      if rows.isEmpty && status == .succeeded {
        rows.append(CommandLogDetailRow(label: "Empty folder", value: ""))
      }
      return CommandLogEntry(
        id: command.id,
        title: "List \(displayPath)",
        entryKind: .desktop,
        isMonospaceTitle: false,
        status: status,
        startedAt: command.startedAt,
        completedAt: command.completedAt,
        workingDirectory: displayPath,
        targetLocation: displayPath,
        threadId: command.threadId,
        threadTitle: command.threadTitle,
        content: .details(rows))
    }

    let status = resolveStatus(from: command)
    let error = errorText(from: command.response)
    return CommandLogEntry(
      id: command.id,
      title: kind,
      entryKind: .desktop,
      isMonospaceTitle: true,
      status: status,
      startedAt: command.startedAt,
      completedAt: command.completedAt,
      workingDirectory: nil,
      threadId: command.threadId,
      threadTitle: command.threadTitle,
      content: .output(text: "", errorText: error, truncatedPath: nil))
  }

  private static func resolveStatus(from command: CommandLog) -> Status {
    guard let response = command.response else { return .running }
    return response["status"].string == "failed" ? .failed : .succeeded
  }

  private static func resolveShellStatus(from command: CommandLog, fallback: Status) -> Status {
    guard let response = command.response else { return fallback }
    if response["status"].string == "failed" { return .failed }
    let session = response["result"]["session"]
    if session["commandState"].string == "running" { return .running }
    if let exitCode = session["exitCode"].number, Int(exitCode) != 0 { return .failed }
    if let shellExitCode = session["shellExitCode"].number, Int(shellExitCode) != 0 {
      return .failed
    }
    return .succeeded
  }

  private static func decodedShellOutput(from response: JSONValue?) -> String {
    guard let base64 = response?["result"]["outputBase64"].string, !base64.isEmpty else {
      return ""
    }
    return TerminalOutputFormatter.clean(TerminalOutputFormatter.decodeBase64(base64))
  }

  private static func errorText(from response: JSONValue?) -> String? {
    guard let response else { return nil }
    if let message = response["error"]["message"].string, !message.isEmpty {
      return message
    }
    if response["status"].string == "failed",
      let message = response["message"].string, !message.isEmpty
    {
      return message
    }
    return nil
  }
}

public enum TerminalOutputFormatter {
  public static func decodeBase64(_ base64: String) -> String {
    guard let data = Data(base64Encoded: base64) else { return "" }
    return String(decoding: data, as: UTF8.self)
  }

  /// Strips ANSI/VT terminal escape sequences and normalizes carriage returns so
  /// captured PTY output reads cleanly in a native log view.
  public static func clean(_ raw: String) -> String {
    guard !raw.isEmpty else { return "" }
    let normalized = raw.replacingOccurrences(of: "\r\n", with: "\n")
    var result = ""
    result.reserveCapacity(normalized.count)
    let scalars = Array(normalized.unicodeScalars)
    var index = 0

    while index < scalars.count {
      let scalar = scalars[index]
      if scalar.value == 0x1B {
        index += 1
        guard index < scalars.count else { break }
        let next = scalars[index].value
        if next == 0x5B {  // CSI: ESC [ ... final byte 0x40...0x7E
          index += 1
          while index < scalars.count {
            let value = scalars[index].value
            index += 1
            if value >= 0x40 && value <= 0x7E { break }
          }
        } else if next == 0x5D {  // OSC: ESC ] ... BEL or ST (ESC \)
          index += 1
          while index < scalars.count {
            let value = scalars[index].value
            if value == 0x07 {
              index += 1
              break
            }
            if value == 0x1B && index + 1 < scalars.count && scalars[index + 1].value == 0x5C {
              index += 2
              break
            }
            index += 1
          }
        } else {
          index += 1
        }
        continue
      }

      if scalar.value == 0x0D {  // Standalone \r overwrites current line
        if let lastNewline = result.lastIndex(of: "\n") {
          result.removeSubrange(result.index(after: lastNewline)..<result.endIndex)
        } else {
          result.removeAll(keepingCapacity: true)
        }
        index += 1
        continue
      }

      if scalar.value == 0x08 {  // Backspace
        if let last = result.last, last != "\n" { result.removeLast() }
        index += 1
        continue
      }

      if scalar.value == 0x09 || scalar.value == 0x0A || scalar.value >= 0x20 {
        result.unicodeScalars.append(scalar)
      }
      index += 1
    }
    return result
  }

  public static func abbreviateHome(
    _ path: String,
    homePath: String = FileManager.default.homeDirectoryForCurrentUser.standardizedFileURL.path
  ) -> String {
    let trimmed = path.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return "~" }
    if trimmed == homePath { return "~" }
    let prefix = homePath.hasSuffix("/") ? homePath : homePath + "/"
    if trimmed.hasPrefix(prefix) {
      return "~/" + trimmed.dropFirst(prefix.count)
    }
    return trimmed
  }

  public static func formatByteCount(_ bytes: Int64) -> String {
    guard bytes >= 0 else { return "0 B" }
    if bytes < 1024 { return "\(bytes) B" }
    let kb = Double(bytes) / 1024
    if kb < 1024 { return String(format: "%.1f KB", kb) }
    let mb = kb / 1024
    if mb < 1024 { return String(format: "%.1f MB", mb) }
    return String(format: "%.1f GB", mb / 1024)
  }
}

/// Reads structured activity records emitted by `okou remote` pipe hosts
/// (`exec`, `upload`, `download`, `pipe`) from `~/.okou/pipe/activity.jsonl`.
public enum RemoteActivityReader {
  public static var defaultDirectoryURL: URL {
    FileManager.default.homeDirectoryForCurrentUser
      .appendingPathComponent(".okou", isDirectory: true)
      .appendingPathComponent("pipe", isDirectory: true)
  }

  public static var defaultLogURL: URL {
    defaultDirectoryURL.appendingPathComponent("activity.jsonl")
  }

  private struct Record: Decodable {
    let id: String
    let kind: String
    let status: String?
    let reason: String?
    let threadId: String?
    let threadTitle: String?
    let command: String?
    let cwd: String?
    let path: String?
    let source: String?
    let destination: String?
    let bytes: Int64?
    let bytesTransferred: Int64?
    let host: String?
    let port: Int?
    let pid: Int32?
    let exitCode: Int?
    let signal: String?
    let startedAt: String?
    let finishedAt: String?
    let stdout: String?
    let stderr: String?
    let stdoutPath: String?
    let stderrPath: String?
    let remoteStdoutPath: String?
    let remoteStderrPath: String?
    let stdoutTruncated: Bool?
    let stderrTruncated: Bool?
    let error: String?
  }

  private struct MergedRecord {
    var id: String
    var kind: String
    var status: String?
    var reason: String?
    var threadId: String?
    var threadTitle: String?
    var command: String?
    var cwd: String?
    var path: String?
    var source: String?
    var destination: String?
    var bytes: Int64?
    var host: String?
    var port: Int?
    var pid: Int32?
    var exitCode: Int?
    var signal: String?
    var startedAt: Date
    var finishedAt: Date?
    var stdout: String?
    var stderr: String?
    var stdoutPath: String?
    var stderrPath: String?
    var stdoutTruncated = false
    var stderrTruncated = false
    var error: String?
  }

  public static func load(
    from url: URL = defaultLogURL,
    homePath: String = FileManager.default.homeDirectoryForCurrentUser.standardizedFileURL.path,
    maxEntries: Int = 100,
    maxOutputBytes: Int = 64 * 1024
  ) -> [CommandLogEntry] {
    guard let data = try? Data(contentsOf: url),
      let text = String(data: data, encoding: .utf8),
      !text.isEmpty
    else { return [] }

    let decoder = JSONDecoder()
    var byId: [String: MergedRecord] = [:]
    var order: [String] = []

    for rawLine in text.split(whereSeparator: \.isNewline) {
      let line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !line.isEmpty, let lineData = line.data(using: .utf8),
        let record = try? decoder.decode(Record.self, from: lineData),
        !record.id.isEmpty
      else { continue }

      let parsedStart = record.startedAt.flatMap(parseISO8601)
      let parsedFinish = record.finishedAt.flatMap(parseISO8601)
      let resolvedStdoutPath = record.remoteStdoutPath ?? record.stdoutPath
      let resolvedStderrPath = record.remoteStderrPath ?? record.stderrPath
      let resolvedBytes = record.bytesTransferred ?? record.bytes

      if var existing = byId[record.id] {
        if !record.kind.isEmpty { existing.kind = record.kind }
        if let status = record.status { existing.status = status }
        if let reason = record.reason, !reason.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
          existing.reason = reason
        }
        if let threadId = record.threadId,
          !threadId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        {
          existing.threadId = threadId
        }
        if let threadTitle = record.threadTitle,
          !threadTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        {
          existing.threadTitle = threadTitle
        }
        if let command = record.command { existing.command = command }
        if let cwd = record.cwd { existing.cwd = cwd }
        if let path = record.path { existing.path = path }
        if let source = record.source { existing.source = source }
        if let destination = record.destination { existing.destination = destination }
        if let resolvedBytes { existing.bytes = resolvedBytes }
        if let host = record.host { existing.host = host }
        if let port = record.port { existing.port = port }
        if let pid = record.pid { existing.pid = pid }
        if let exitCode = record.exitCode { existing.exitCode = exitCode }
        if let signal = record.signal { existing.signal = signal }
        if let parsedStart { existing.startedAt = parsedStart }
        if let parsedFinish { existing.finishedAt = parsedFinish }
        if let stdout = record.stdout { existing.stdout = stdout }
        if let stderr = record.stderr { existing.stderr = stderr }
        if let resolvedStdoutPath { existing.stdoutPath = resolvedStdoutPath }
        if let resolvedStderrPath { existing.stderrPath = resolvedStderrPath }
        if record.stdoutTruncated == true { existing.stdoutTruncated = true }
        if record.stderrTruncated == true { existing.stderrTruncated = true }
        if let error = record.error { existing.error = error }
        byId[record.id] = existing
      } else {
        order.append(record.id)
        byId[record.id] = MergedRecord(
          id: record.id,
          kind: record.kind,
          status: record.status,
          reason: record.reason,
          threadId: record.threadId,
          threadTitle: record.threadTitle,
          command: record.command,
          cwd: record.cwd,
          path: record.path,
          source: record.source,
          destination: record.destination,
          bytes: resolvedBytes,
          host: record.host,
          port: record.port,
          pid: record.pid,
          exitCode: record.exitCode,
          signal: record.signal,
          startedAt: parsedStart ?? Date(),
          finishedAt: parsedFinish,
          stdout: record.stdout,
          stderr: record.stderr,
          stdoutPath: resolvedStdoutPath,
          stderrPath: resolvedStderrPath,
          stdoutTruncated: record.stdoutTruncated == true,
          stderrTruncated: record.stderrTruncated == true,
          error: record.error)
      }
    }

    let entries = order.compactMap { byId[$0] }.compactMap { record in
      buildEntry(from: record, homePath: homePath, maxOutputBytes: maxOutputBytes)
    }
    return Array(entries.sorted { $0.startedAt > $1.startedAt }.prefix(maxEntries))
  }

  private static func buildEntry(
    from record: MergedRecord,
    homePath: String,
    maxOutputBytes: Int
  ) -> CommandLogEntry? {
    let status = resolveStatus(record)
    let cwd = record.cwd.map { TerminalOutputFormatter.abbreviateHome($0, homePath: homePath) }

    let cleanReason = record.reason?
      .split(whereSeparator: \.isWhitespace)
      .joined(separator: " ")
    let nonEmptyReason = (cleanReason?.isEmpty == false) ? cleanReason : nil

    switch record.kind {
    case "exec":
      let rawCommand = record.command?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
      guard !rawCommand.isEmpty || nonEmptyReason != nil else { return nil }
      let title = nonEmptyReason ?? rawCommand
      let isMonospace = nonEmptyReason == nil
      let stdoutText = readOutput(
        inline: record.stdout, filePath: record.stdoutPath, maxBytes: maxOutputBytes)
      let stderrText = readOutput(
        inline: record.stderr, filePath: record.stderrPath, maxBytes: maxOutputBytes)
      let combinedError = [stderrText, record.error].compactMap { part -> String? in
        guard let part, !part.isEmpty else { return nil }
        return part
      }.joined(separator: "\n")
      let truncatedPath: String?
      if record.stdoutTruncated, let path = record.stdoutPath,
        FileManager.default.fileExists(atPath: path)
      {
        truncatedPath = path
      } else if record.stderrTruncated, let path = record.stderrPath,
        FileManager.default.fileExists(atPath: path)
      {
        truncatedPath = path
      } else {
        truncatedPath = nil
      }
      let pid = status == .running ? record.pid.flatMap { $0 > 0 ? $0 : nil } : nil
      return CommandLogEntry(
        id: record.id,
        title: title,
        command: rawCommand.isEmpty ? nil : rawCommand,
        entryKind: .exec,
        isMonospaceTitle: isMonospace,
        status: status,
        startedAt: record.startedAt,
        completedAt: record.finishedAt,
        workingDirectory: cwd,
        targetLocation: cwd,
        exitCode: record.exitCode,
        threadId: record.threadId,
        threadTitle: record.threadTitle,
        content: .output(
          text: stdoutText,
          errorText: combinedError.isEmpty ? nil : combinedError,
          truncatedPath: truncatedPath),
        stoppablePID: pid)

    case "upload", "download":
      let isUpload = record.kind == "upload"
      let entryKind: CommandLogEntry.EntryKind = isUpload ? .upload : .download
      let rawTarget = (isUpload ? record.destination : record.source) ?? record.path ?? ""
      let displayTarget =
        rawTarget.isEmpty
        ? nil : TerminalOutputFormatter.abbreviateHome(rawTarget, homePath: homePath)
      let fileName =
        rawTarget.isEmpty ? nil : URL(fileURLWithPath: rawTarget).lastPathComponent
      let verb = isUpload ? "Upload" : "Download"
      let fallbackTitle = fileName.map { "\(verb) \($0)" } ?? verb
      let title = nonEmptyReason ?? fallbackTitle
      if let error = record.error, !error.isEmpty {
        return CommandLogEntry(
          id: record.id,
          title: title,
          entryKind: entryKind,
          isMonospaceTitle: false,
          status: status,
          startedAt: record.startedAt,
          completedAt: record.finishedAt,
          workingDirectory: nil,
          targetLocation: displayTarget,
          threadId: record.threadId,
          threadTitle: record.threadTitle,
          content: .output(text: "", errorText: error, truncatedPath: nil))
      }
      var rows: [CommandLogDetailRow] = []
      if nonEmptyReason != nil {
        rows.append(CommandLogDetailRow(label: "Action", value: verb))
      }
      if let displayTarget {
        rows.append(
          CommandLogDetailRow(label: isUpload ? "Destination" : "Source", value: displayTarget))
      }
      if let bytes = record.bytes {
        rows.append(
          CommandLogDetailRow(label: "Size", value: TerminalOutputFormatter.formatByteCount(bytes)))
      }
      return CommandLogEntry(
        id: record.id,
        title: title,
        entryKind: entryKind,
        isMonospaceTitle: false,
        status: status,
        startedAt: record.startedAt,
        completedAt: record.finishedAt,
        workingDirectory: nil,
        targetLocation: displayTarget,
        threadId: record.threadId,
        threadTitle: record.threadTitle,
        content: .details(rows))

    case "pipe":
      let host = record.host ?? "localhost"
      let address = record.port.map { "\(host):\($0)" } ?? host
      let title = nonEmptyReason ?? "Forward \(address)"
      let stateLabel = status == .running ? "Open" : status == .failed ? "Failed" : "Closed"
      let rows = [
        CommandLogDetailRow(label: "Address", value: address),
        CommandLogDetailRow(label: "Status", value: stateLabel),
      ]
      return CommandLogEntry(
        id: record.id,
        title: title,
        entryKind: .pipe,
        isMonospaceTitle: false,
        status: status,
        startedAt: record.startedAt,
        completedAt: record.finishedAt,
        workingDirectory: nil,
        targetLocation: address,
        threadId: record.threadId,
        threadTitle: record.threadTitle,
        content: .details(rows))

    default:
      return nil
    }
  }

  private static func resolveStatus(_ record: MergedRecord) -> CommandLogEntry.Status {
    switch record.status {
    case "running":
      return .running
    case "failed":
      return .failed
    case "succeeded":
      return .succeeded
    case "exited":
      if record.signal != nil { return .failed }
      if let exitCode = record.exitCode, exitCode != 0 { return .failed }
      return .succeeded
    default:
      if record.error != nil || record.signal != nil { return .failed }
      if let exitCode = record.exitCode { return exitCode == 0 ? .succeeded : .failed }
      return record.finishedAt == nil ? .running : .succeeded
    }
  }

  private static func readOutput(inline: String?, filePath: String?, maxBytes: Int) -> String {
    if let inline, !inline.isEmpty {
      return TerminalOutputFormatter.clean(inline)
    }
    guard let filePath, !filePath.isEmpty,
      let handle = try? FileHandle(forReadingFrom: URL(fileURLWithPath: filePath))
    else { return "" }
    defer { try? handle.close() }
    guard let data = try? handle.read(upToCount: maxBytes), !data.isEmpty else { return "" }
    return TerminalOutputFormatter.clean(String(decoding: data, as: UTF8.self))
  }

  private static func parseISO8601(_ value: String) -> Date? {
    let fractional = ISO8601DateFormatter()
    fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    if let date = fractional.date(from: value) { return date }
    let plain = ISO8601DateFormatter()
    plain.formatOptions = [.withInternetDateTime]
    return plain.date(from: value)
  }
}

/// Watches `~/.okou/pipe` for updates to `activity.jsonl`.
public final class RemoteActivityWatcher: @unchecked Sendable {
  private let lock = NSLock()
  private let queue = DispatchQueue(label: "ai.okou.desktop.remote-activity-watch")
  private var stream: FSEventStreamRef?
  private let onChange: @Sendable () -> Void

  public init(directoryURL: URL = RemoteActivityReader.defaultDirectoryURL, onChange: @escaping @Sendable () -> Void) {
    self.onChange = onChange
    let path = directoryURL.path
    guard FileManager.default.fileExists(atPath: path) else { return }
    var context = FSEventStreamContext(
      version: 0,
      info: Unmanaged.passUnretained(self).toOpaque(),
      retain: nil,
      release: nil,
      copyDescription: nil)
    let callback: FSEventStreamCallback = { _, info, _, _, _, _ in
      guard let info else { return }
      let watcher = Unmanaged<RemoteActivityWatcher>.fromOpaque(info).takeUnretainedValue()
      watcher.onChange()
    }
    let flags = FSEventStreamCreateFlags(
      kFSEventStreamCreateFlagUseCFTypes | kFSEventStreamCreateFlagFileEvents
        | kFSEventStreamCreateFlagNoDefer)
    if let stream = FSEventStreamCreate(
      kCFAllocatorDefault,
      callback,
      &context,
      [path] as CFArray,
      FSEventStreamEventId(kFSEventStreamEventIdSinceNow),
      0.25,
      flags)
    {
      FSEventStreamSetDispatchQueue(stream, queue)
      FSEventStreamStart(stream)
      self.stream = stream
    }
  }

  public var isWatching: Bool {
    lock.lock()
    defer { lock.unlock() }
    return stream != nil
  }

  public func stop() {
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

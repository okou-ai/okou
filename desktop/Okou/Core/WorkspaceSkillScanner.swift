import CryptoKit
import Foundation

public struct WorkspaceSkillEntry: Equatable, Sendable {
  public let name: String
  public let description: String?
  public let argumentHint: String?
  public let path: String
  public let scope: String

  public init(
    name: String,
    description: String?,
    argumentHint: String?,
    path: String,
    scope: String
  ) {
    self.name = name
    self.description = description
    self.argumentHint = argumentHint
    self.path = path
    self.scope = scope
  }

  public var jsonValue: JSONValue {
    .object([
      "name": .string(name),
      "description": description.map(JSONValue.string) ?? .null,
      "argumentHint": argumentHint.map(JSONValue.string) ?? .null,
      "path": .string(path),
      "scope": .string(scope),
    ])
  }
}

public struct WorkspaceSkillScanResult: Equatable, Sendable {
  public let skills: [WorkspaceSkillEntry]
  public let hash: String

  public init(skills: [WorkspaceSkillEntry], hash: String) {
    self.skills = skills
    self.hash = hash
  }
}

/// Discovers local Claude Code, Codex, and Antigravity skills without requiring
/// Shell or Accessibility permissions.
public struct WorkspaceSkillScanner: Sendable {
  private static let maxSkills = 500
  private static let maxDescriptionChars = 2000
  private static let maxArgumentHintChars = 300
  private static let maxSkillFileBytes = 256 * 1024

  private let home: URL

  public init(home: URL = FileManager.default.homeDirectoryForCurrentUser) {
    self.home = home.standardizedFileURL
  }

  public func scanPersonalSkills() -> WorkspaceSkillScanResult {
    let roots: [(URL, Bool, Bool)] = [
      (home.appendingPathComponent(".agents/skills"), true, false),
      (home.appendingPathComponent(".claude/skills"), true, false),
      (home.appendingPathComponent(".claude/commands"), false, false),
      (home.appendingPathComponent(".gemini/config/skills"), true, false),
      (home.appendingPathComponent(".gemini/skills"), true, false),
      (home.appendingPathComponent(".gemini/antigravity/skills"), true, false),
      (home.appendingPathComponent(".codex/skills"), true, true),
    ]
    var seen = Set<String>()
    var entries: [WorkspaceSkillEntry] = []
    for (root, isSkillDir, skipSystem) in roots {
      let found = Self.scanRoot(
        root,
        isSkillDirectory: isSkillDir,
        skipSystemFolder: skipSystem,
        scope: "personal",
        basePathForRelative: home.path,
        relativePrefix: "~/"
      )
      for item in found {
        let key = item.name.lowercased()
        if seen.insert(key).inserted {
          entries.append(item)
        }
        if entries.count >= Self.maxSkills { break }
      }
      if entries.count >= Self.maxSkills { break }
    }
    return Self.finalize(entries)
  }

  public func scanWorkspaceSkills(workspacePath: String) -> WorkspaceSkillScanResult {
    let workspaceURL = URL(fileURLWithPath: workspacePath).standardizedFileURL
    let ancestors = Self.ancestorDirectoriesToGitRoot(startingAt: workspaceURL)
    let relativeSubdirs: [(String, Bool)] = [
      (".agents/skills", true),
      (".agent/skills", true),
      (".claude/skills", true),
      (".claude/commands", false),
      (".codex/skills", true),
    ]
    var seen = Set<String>()
    var entries: [WorkspaceSkillEntry] = []
    let workspaceRootPath = workspaceURL.path

    for directory in ancestors {
      for (subdir, isSkillDir) in relativeSubdirs {
        let root = directory.appendingPathComponent(subdir)
        let isSameAsWorkspace = directory.path == workspaceRootPath
        let found = Self.scanRoot(
          root,
          isSkillDirectory: isSkillDir,
          skipSystemFolder: false,
          scope: "workspace",
          basePathForRelative: isSameAsWorkspace ? workspaceRootPath : nil,
          relativePrefix: ""
        )
        for item in found {
          let key = item.name.lowercased()
          if seen.insert(key).inserted {
            entries.append(item)
          }
          if entries.count >= Self.maxSkills { break }
        }
        if entries.count >= Self.maxSkills { break }
      }
      if entries.count >= Self.maxSkills { break }
    }
    return Self.finalize(entries)
  }

  public func watchedSkillDirectories(for workspacePaths: [String]) -> [String] {
    var directories = Set<String>()
    let personalCandidates = [
      ".agents/skills",
      ".claude/skills",
      ".claude/commands",
      ".gemini/config/skills",
      ".gemini/skills",
      ".gemini/antigravity/skills",
      ".codex/skills",
    ]
    for relative in personalCandidates {
      let url = home.appendingPathComponent(relative).standardizedFileURL
      if FileManager.default.fileExists(atPath: url.path) {
        directories.insert(url.path)
      }
    }
    for workspacePath in workspacePaths {
      let workspaceURL = URL(fileURLWithPath: workspacePath).standardizedFileURL
      for ancestor in Self.ancestorDirectoriesToGitRoot(startingAt: workspaceURL) {
        for relative in [".agents", ".agent", ".claude", ".codex"] {
          let url = ancestor.appendingPathComponent(relative).standardizedFileURL
          if FileManager.default.fileExists(atPath: url.path) {
            directories.insert(url.path)
          }
        }
      }
    }
    return directories.sorted()
  }

  private static func ancestorDirectoriesToGitRoot(startingAt url: URL) -> [URL] {
    let fm = FileManager.default
    var current = url.standardizedFileURL
    var results: [URL] = []
    var guardCount = 0
    while guardCount < 64 {
      guardCount += 1
      results.append(current)
      let gitPath = current.appendingPathComponent(".git").path
      if fm.fileExists(atPath: gitPath) {
        break
      }
      let parent = current.deletingLastPathComponent().standardizedFileURL
      if parent.path == current.path {
        // Not inside a git repo: stop at the workspace folder itself.
        return [url.standardizedFileURL]
      }
      current = parent
    }
    return results
  }

  private static func scanRoot(
    _ root: URL,
    isSkillDirectory: Bool,
    skipSystemFolder: Bool,
    scope: String,
    basePathForRelative: String?,
    relativePrefix: String
  ) -> [WorkspaceSkillEntry] {
    let fm = FileManager.default
    var isDir: ObjCBool = false
    guard fm.fileExists(atPath: root.path, isDirectory: &isDir), isDir.boolValue else {
      return []
    }
    guard
      let children = try? fm.contentsOfDirectory(
        at: root,
        includingPropertiesForKeys: [.isDirectoryKey, .isRegularFileKey, .isSymbolicLinkKey],
        options: [.skipsPackageDescendants]
      )
    else {
      return []
    }

    let sortedChildren = children.sorted {
      $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending
    }
    var entries: [WorkspaceSkillEntry] = []

    for child in sortedChildren {
      let fileName = child.lastPathComponent
      if fileName.isEmpty { continue }
      if skipSystemFolder && fileName == ".system" { continue }
      if fileName.hasPrefix(".") { continue }

      if isSkillDirectory {
        var childIsDir: ObjCBool = false
        guard fm.fileExists(atPath: child.path, isDirectory: &childIsDir), childIsDir.boolValue
        else { continue }
        let skillFile = child.appendingPathComponent("SKILL.md")
        guard fm.isReadableFile(atPath: skillFile.path) else { continue }
        if let entry = parseSkillFile(
          skillFile,
          defaultName: fileName,
          scope: scope,
          basePathForRelative: basePathForRelative,
          relativePrefix: relativePrefix
        ) {
          entries.append(entry)
        }
      } else {
        guard fileName.lowercased().hasSuffix(".md") else { continue }
        var childIsDir: ObjCBool = false
        guard fm.fileExists(atPath: child.path, isDirectory: &childIsDir), !childIsDir.boolValue
        else { continue }
        let stem = String(fileName.dropLast(3))
        guard !stem.isEmpty else { continue }
        if let entry = parseSkillFile(
          child,
          defaultName: stem,
          scope: scope,
          basePathForRelative: basePathForRelative,
          relativePrefix: relativePrefix
        ) {
          entries.append(entry)
        }
      }
    }
    return entries
  }

  private static func parseSkillFile(
    _ fileURL: URL,
    defaultName: String,
    scope: String,
    basePathForRelative: String?,
    relativePrefix: String
  ) -> WorkspaceSkillEntry? {
    guard
      let attrs = try? FileManager.default.attributesOfItem(atPath: fileURL.path),
      let fileSize = attrs[.size] as? NSNumber,
      fileSize.intValue <= maxSkillFileBytes,
      let content = try? String(contentsOf: fileURL, encoding: .utf8)
    else {
      return nil
    }

    let frontmatter = parseFrontmatter(content)
    if let userInvocable = frontmatter["user-invocable"]?.lowercased(),
      userInvocable == "false" || userInvocable == "no"
    {
      return nil
    }

    let rawName = (frontmatter["name"] ?? defaultName).trimmingCharacters(in: .whitespacesAndNewlines)
    guard !rawName.isEmpty else { return nil }
    let name = String(rawName.prefix(120))

    let description = frontmatter["description"]
      .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
      .flatMap { $0.isEmpty ? nil : String($0.prefix(maxDescriptionChars)) }

    let argumentHint = frontmatter["argument-hint"]
      .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
      .flatMap { $0.isEmpty ? nil : String($0.prefix(maxArgumentHintChars)) }

    let formattedPath = formatPath(
      fileURL.standardizedFileURL.path,
      basePath: basePathForRelative,
      prefix: relativePrefix
    )
    return WorkspaceSkillEntry(
      name: name,
      description: description,
      argumentHint: argumentHint,
      path: formattedPath,
      scope: scope
    )
  }

  private static func formatPath(_ absolutePath: String, basePath: String?, prefix: String) -> String {
    guard let basePath else { return absolutePath }
    let normalizedBase = basePath.hasSuffix("/") ? basePath : basePath + "/"
    if absolutePath.hasPrefix(normalizedBase) {
      return prefix + String(absolutePath.dropFirst(normalizedBase.count))
    }
    return absolutePath
  }

  private static func parseFrontmatter(_ content: String) -> [String: String] {
    let normalized = content.replacingOccurrences(of: "\r\n", with: "\n")
    guard normalized.hasPrefix("---\n") else { return [:] }
    let body = normalized.dropFirst(4)
    guard let endRange = body.range(of: "\n---") else { return [:] }
    let header = String(body[..<endRange.lowerBound])

    var values: [String: String] = [:]
    var currentKey: String?
    var multilineBuffer: [String] = []

    func flushMultiline() {
      guard let key = currentKey, !multilineBuffer.isEmpty else { return }
      values[key] = multilineBuffer.joined(separator: " ").trimmingCharacters(in: .whitespacesAndNewlines)
      multilineBuffer.removeAll()
      currentKey = nil
    }

    for line in header.split(separator: "\n", omittingEmptySubsequences: false) {
      let text = String(line)
      if let key = currentKey, (text.hasPrefix("  ") || text.hasPrefix("\t")) {
        multilineBuffer.append(text.trimmingCharacters(in: .whitespaces))
        continue
      } else {
        flushMultiline()
      }
      guard let colon = text.firstIndex(of: ":") else { continue }
      let key = String(text[..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
      guard !key.isEmpty else { continue }
      let rawValue = String(text[text.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
      if rawValue == "|" || rawValue == ">" || rawValue == "|-" || rawValue == ">-" || rawValue.isEmpty {
        currentKey = key
        multilineBuffer = []
      } else {
        values[key] = unquoteYAMLValue(rawValue)
      }
    }
    flushMultiline()
    return values
  }

  private static func unquoteYAMLValue(_ value: String) -> String {
    if (value.hasPrefix("\"") && value.hasSuffix("\""))
      || (value.hasPrefix("'") && value.hasSuffix("'"))
    {
      if value.count >= 2 {
        return String(value.dropFirst().dropLast())
      }
    }
    return value
  }

  private static func finalize(_ entries: [WorkspaceSkillEntry]) -> WorkspaceSkillScanResult {
    let sorted = entries.sorted {
      let lhs = $0.name.localizedCaseInsensitiveCompare($1.name)
      if lhs != .orderedSame { return lhs == .orderedAscending }
      return $0.path < $1.path
    }
    let payload = JSONValue.array(sorted.map(\.jsonValue))
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    let encoded = (try? encoder.encode(payload)) ?? Data()
    let digest = SHA256.hash(data: encoded)
    let hash = digest.map { String(format: "%02x", $0) }.joined()
    return WorkspaceSkillScanResult(skills: sorted, hash: hash)
  }
}

import Darwin
import Foundation

/// Lists subdirectories on the local computer for workspace selection without
/// requiring Accessibility, Screen Recording, or Shell permissions.
public struct DirectoryBrowser: Sendable {
  public static let capabilities = [
    ComputerUseCommandClaim.Command.Kind.directoriesList.rawValue
  ]

  private let home: URL
  private let maxDirectories: Int

  public init(
    home: URL = FileManager.default.homeDirectoryForCurrentUser,
    maxDirectories: Int = 200
  ) {
    self.home = home
    self.maxDirectories = maxDirectories
  }

  public func list(path rawPath: String?, budget: TimeInterval) async -> JSONValue {
    let home = self.home
    let maxDirectories = self.maxDirectories
    return await withTaskGroup(of: JSONValue?.self) { group in
      group.addTask {
        await Task.detached(priority: .userInitiated) {
          Self.listSynchronously(rawPath: rawPath, home: home, maxDirectories: maxDirectories)
        }.value
      }
      group.addTask {
        try? await Task.sleep(for: .seconds(budget))
        return nil
      }
      let first = await group.next() ?? nil
      group.cancelAll()
      if let result = first {
        return result
      }
      return DesktopFailure("command_timeout", "Directory listing did not finish in time").response
    }
  }

  private static func listSynchronously(
    rawPath: String?,
    home: URL,
    maxDirectories: Int
  ) -> JSONValue {
    let fileManager = FileManager()
    let homePath = home.standardizedFileURL.path
    let trimmed = rawPath?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    if trimmed.contains("\0") {
      return DesktopFailure("invalid_arguments", "Directory path is invalid").response
    }

    let expanded: String
    if trimmed.isEmpty || trimmed == "~" {
      expanded = homePath
    } else if trimmed.hasPrefix("~/") {
      let suffix = String(trimmed.dropFirst(2))
      expanded = suffix.isEmpty ? homePath : home.appendingPathComponent(suffix).path
    } else if trimmed.hasPrefix("/") {
      expanded = trimmed
    } else {
      return DesktopFailure(
        "invalid_arguments", "Directory path must be absolute or start with ~"
      ).response
    }

    let resolvedURL = URL(fileURLWithPath: expanded).standardizedFileURL
    let resolvedPath = resolvedURL.path

    var isDirectory: ObjCBool = false
    guard fileManager.fileExists(atPath: resolvedPath, isDirectory: &isDirectory) else {
      return DesktopFailure("invalid_arguments", "Directory does not exist").response
    }
    guard isDirectory.boolValue else {
      return DesktopFailure("invalid_arguments", "Path is not a directory").response
    }

    let keys: [URLResourceKey] = [.isDirectoryKey, .isPackageKey, .isSymbolicLinkKey]
    let children: [URL]
    do {
      children = try fileManager.contentsOfDirectory(
        at: resolvedURL,
        includingPropertiesForKeys: keys,
        options: [.skipsHiddenFiles])
    } catch {
      let nsError = error as NSError
      if (nsError.domain == NSCocoaErrorDomain && nsError.code == NSFileReadNoPermissionError)
        || (nsError.domain == NSPOSIXErrorDomain
          && (nsError.code == Int(EACCES) || nsError.code == Int(EPERM)))
      {
        return DesktopFailure("permission_denied", "Permission denied reading directory").response
      }
      if (nsError.domain == NSCocoaErrorDomain && nsError.code == NSFileReadNoSuchFileError)
        || (nsError.domain == NSPOSIXErrorDomain && nsError.code == Int(ENOENT))
      {
        return DesktopFailure("invalid_arguments", "Directory does not exist").response
      }
      return DesktopFailure("invalid_arguments", error.localizedDescription).response
    }

    var entries: [(name: String, path: String)] = []
    let keySet = Set(keys)
    for child in children {
      let name = child.lastPathComponent
      if name.isEmpty || name.hasPrefix(".") { continue }
      guard let values = try? child.resourceValues(forKeys: keySet) else { continue }
      let entryIsDirectory: Bool
      let entryIsPackage: Bool
      if values.isSymbolicLink == true {
        let target = child.resolvingSymlinksInPath()
        guard
          let targetValues = try? target.resourceValues(forKeys: [.isDirectoryKey, .isPackageKey])
        else { continue }
        entryIsDirectory = targetValues.isDirectory == true
        entryIsPackage = targetValues.isPackage == true
      } else {
        entryIsDirectory = values.isDirectory == true
        entryIsPackage = values.isPackage == true
      }
      guard entryIsDirectory && !entryIsPackage else { continue }
      let logicalPath = resolvedURL.appendingPathComponent(name).standardizedFileURL.path
      entries.append((name: name, path: logicalPath))
    }

    entries.sort {
      $0.name.localizedStandardCompare($1.name) == .orderedAscending
    }

    let truncated = entries.count > maxDirectories
    let visible = entries.prefix(maxDirectories)
    let directoryValues: [JSONValue] = visible.map { entry in
      .object(["name": .string(entry.name), "path": .string(entry.path)])
    }
    let parentPath: JSONValue =
      resolvedPath == "/"
      ? .null
      : .string(resolvedURL.deletingLastPathComponent().standardizedFileURL.path)

    return .object([
      "status": .string("succeeded"),
      "result": .object([
        "path": .string(resolvedPath),
        "parentPath": parentPath,
        "homePath": .string(homePath),
        "directories": .array(directoryValues),
        "truncated": .bool(truncated),
      ]),
    ])
  }
}

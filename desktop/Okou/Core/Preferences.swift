import Foundation

private extension DesktopSessionIdentity {
  var chatScope: JSONValue? {
    organizationId.map { .strings([userId, sessionId, $0]) }
  }
}

public final class Preferences {
  public let url: URL
  private var values: [String: JSONValue]
  public init(directory: URL) throws {
    url = directory.appendingPathComponent("desktop-preferences.json")
    if FileManager.default.fileExists(atPath: url.path) {
      let value = try JSONDecoder().decode(JSONValue.self, from: Data(contentsOf: url))
      guard let object = value.object else {
        throw DesktopFailure("invalid_preferences", "Desktop preferences must be an object")
      }
      values = object
    } else {
      values = [:]
    }
  }
  public var installationId: String {
    get throws {
      if let stored = values["computerUseInstallationId"] {
        guard let existing = stored.string, UUID(uuidString: existing) != nil else {
          throw DesktopFailure(
            "invalid_preferences", "The stored Computer Use installation ID is invalid")
        }
        return existing
      }
      let id = UUID().uuidString.lowercased()
      try set("computerUseInstallationId", .string(id))
      return id
    }
  }
  public func takeConnectionGuide(status: String) throws -> Bool {
    guard status == "online", !bool("connectionGuideShown") else { return false }
    try set("connectionGuideShown", .bool(true))
    return true
  }

  // This selects the initial URL. The loaded page must still verify its user and workspace.
  public func canResumeChat(for owner: DesktopSessionIdentity) -> Bool {
    guard let scope = owner.chatScope else { return false }
    return values["chatSession"] == scope
  }

  public func setChatSession(_ owner: DesktopSessionIdentity?) throws {
    try set("chatSession", owner?.chatScope ?? .null)
  }

  public func bool(_ key: String) -> Bool { values[key]?.bool == true }
  public func number(_ key: String) -> Double? { values[key]?.number }
  public func string(_ key: String) -> String? { values[key]?.string }
  public func set(_ key: String, _ value: JSONValue) throws {
    try set([key: value])
  }
  public func set(_ entries: [String: JSONValue]) throws {
    var updated = values
    updated.merge(entries) { _, new in new }
    try FileManager.default.createDirectory(
      at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
    try JSONEncoder().encode(JSONValue.object(updated)).write(to: url, options: .atomic)
    try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    values = updated
  }
}

public enum LogsLayout {
  public static let sidebarWidthKey = "logsSidebarWidth"
  public static let detailHeightKey = "logsDetailHeight"

  public static let defaultSidebarWidth: Double = 224
  public static let minSidebarWidth: Double = 170
  public static let minMainWidth: Double = 460

  public static let defaultDetailHeight: Double = 256
  public static let minDetailHeight: Double = 160
  public static let minTableHeight: Double = 180

  public static func persistedSidebarWidth(from preferences: Preferences) -> Double {
    guard let saved = preferences.number(sidebarWidthKey), saved.isFinite else {
      return defaultSidebarWidth
    }
    return max(minSidebarWidth, saved.rounded())
  }

  public static func clampedSidebarWidth(_ proposed: Double, containerWidth: Double) -> Double {
    let target = proposed.isFinite ? proposed : defaultSidebarWidth
    let maxAllowed: Double
    if containerWidth.isFinite && containerWidth > 0 {
      maxAllowed = max(minSidebarWidth, containerWidth - minMainWidth)
    } else {
      maxAllowed = max(minSidebarWidth, target)
    }
    return min(maxAllowed, max(minSidebarWidth, target)).rounded()
  }

  public static func persistedDetailHeight(from preferences: Preferences) -> Double {
    guard let saved = preferences.number(detailHeightKey), saved.isFinite else {
      return defaultDetailHeight
    }
    return max(minDetailHeight, saved.rounded())
  }

  public static func clampedDetailHeight(_ proposed: Double, containerHeight: Double) -> Double {
    let target = proposed.isFinite ? proposed : defaultDetailHeight
    let maxAllowed: Double
    if containerHeight.isFinite && containerHeight > 0 {
      maxAllowed = max(minDetailHeight, containerHeight - minTableHeight)
    } else {
      maxAllowed = max(minDetailHeight, target)
    }
    return min(maxAllowed, max(minDetailHeight, target)).rounded()
  }
}

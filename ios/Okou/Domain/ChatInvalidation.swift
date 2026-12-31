import Foundation

/// The published server version is a hint only. It never supplies an editor or merge base.
struct DraftVersion: Decodable, Hashable, Sendable {
  let epoch: Int
  let revision: Int
  let signature: String

  static func decode(_ payload: Any?) -> Self? {
    let data: Data
    if let text = payload as? String {
      data = Data(text.utf8)
    } else if let object = payload as? [String: Any], JSONSerialization.isValidJSONObject(object),
      let encoded = try? JSONSerialization.data(withJSONObject: object)
    {
      data = encoded
    } else {
      return nil
    }
    guard let version = try? JSONDecoder().decode(Self.self, from: data),
      version.epoch >= 0, version.revision >= 0, version.signature.utf8.count == 64
    else { return nil }
    return version
  }
}

/// Realtime signals select durable reads; their payloads are never chat state.
enum ChatInvalidation: Hashable, Sendable {
  case startup
  case initialSubscriptions
  case foregroundResume
  case realtimeResume
  case realtimeGap
  case computerAccess
  case artifactDirectory
  case connectorAccounts
  case draft(String, DraftVersion?)
  case mailDraft(id: String)
  case remoteDevices
  case runModels
  case modelPreference
  case threadList
  case indicators
  case forYou
  case history(threadID: String)
  case detail(threadID: String)
  case usage(threadID: String)
  case readCursor
  case reconnected

  var requiresFullRefresh: Bool {
    self == .startup || self == .initialSubscriptions || self == .reconnected
      || self == .foregroundResume || self == .realtimeGap
  }

  /// Match Web's list baseline: startup, explicit changes, manual retry, and lost continuity.
  var refreshesThreadList: Bool {
    self == .startup || self == .threadList || self == .reconnected || self == .realtimeGap
  }

  var coordinatesModelRecovery: Bool {
    self == .foregroundResume || self == .realtimeResume || self == .realtimeGap
  }

  init?(notification: String, data: Any? = nil) {
    switch notification {
    // Thread and run changes still publish desktopShellAuthorizationChanged for Cloud Browser.
    case "computerUseHostsChanged", "desktopShellAuthorizationChanged",
      "browserSessionChanged", "bankingAccessChanged", "wallet:changed":
      self = .computerAccess
    case "artifact:changed": self = .artifactDirectory
    case "connector:changed", "connectorAccountAccessChanged", "connectorPermissionUpdated":
      self = .connectorAccounts
    case "runModelsChanged": self = .runModels
    case "remoteDevicesChanged": self = .remoteDevices
    case "userPreferenceChanged": self = .modelPreference
    case "agentSuggestionsChanged": self = .forYou
    case "threadListChanged": self = .threadList
    case "chatIndicatorsChanged": self = .indicators
    case "chatThreadReadCursorUpdated": self = .readCursor
    default:
      guard let scoped = Self.scopedChange(notification, data: data) else { return nil }
      self = scoped
    }
  }

  private static func scopedChange(_ notification: String, data: Any?) -> Self? {
    let draftPrefix = "draftChanged:"
    if notification.hasPrefix(draftPrefix) {
      let id = String(notification.dropFirst(draftPrefix.count))
      guard id == "new" || UUID(uuidString: id) != nil else { return nil }
      return .draft(id.lowercased(), DraftVersion.decode(data))
    }
    let mailPrefix = "mailDraftChanged:"
    if notification.hasPrefix(mailPrefix) {
      let id = String(notification.dropFirst(mailPrefix.count))
      guard UUID(uuidString: id) != nil else { return nil }
      return .mailDraft(id: id.lowercased())
    }
    let prefixes = [
      "chatThreadMessageCreated:",
      "chatThreadDetailChanged:",
      "chatThreadUsageChanged:",
      "browserUserActionChanged:"
    ]
    guard let prefix = prefixes.first(where: { notification.hasPrefix($0) }) else { return nil }
    let id = String(notification.dropFirst(prefix.count))
    guard UUID(uuidString: id) != nil else { return nil }
    switch prefix {
    case prefixes[0]: return .history(threadID: id)
    case prefixes[1]: return .detail(threadID: id)
    case prefixes[2]: return .usage(threadID: id)
    default: return .computerAccess
    }
  }
}

enum RealtimeConnectionStatus: Sendable {
  case connecting, connected, unavailable, disconnected
}

enum ChatSynchronizationState: Equatable {
  case updating, updateFailed

  var isFailure: Bool { self == .updateFailed }

  var label: String {
    switch self {
    case .updating: String(localized: "Updating chats…")
    case .updateFailed: String(localized: "Unable to update chats")
    }
  }
}

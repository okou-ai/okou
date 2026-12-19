import Foundation

/// Realtime signals select durable reads; their payloads are never chat state.
enum ChatInvalidation: Hashable, Sendable {
  case startup
  case initialSubscriptions
  case foregroundResume
  case realtimeResume
  case realtimeGap
  case computerAccess
  case connectorAccounts
  case draft(String)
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

  init?(notification: String) {
    switch notification {
    case "computerUseHostsChanged", "desktopShellAuthorizationChanged",
      "browserSessionChanged", "bankingAccessChanged", "wallet:changed",
      "connectorPermissionUpdated":
      self = .computerAccess
    case "connector:changed": self = .connectorAccounts
    case "runModelsChanged": self = .runModels
    case "remoteDevicesChanged": self = .remoteDevices
    case "userPreferenceChanged": self = .modelPreference
    case "agentSuggestionsChanged": self = .forYou
    case "threadListChanged": self = .threadList
    case "chatIndicatorsChanged": self = .indicators
    case "chatThreadReadCursorUpdated": self = .readCursor
    default:
      let actionPrefix = "browserUserActionChanged:"
      if notification.hasPrefix(actionPrefix) {
        let id = String(notification.dropFirst(actionPrefix.count))
        guard UUID(uuidString: id) != nil else { return nil }
        self = .computerAccess
        return
      }
      let draftPrefix = "draftChanged:"
      if notification.hasPrefix(draftPrefix) {
        let id = String(notification.dropFirst(draftPrefix.count))
        guard id == "new" || UUID(uuidString: id) != nil else { return nil }
        self = .draft(id.lowercased())
        return
      }
      let mailPrefix = "mailDraftChanged:"
      if notification.hasPrefix(mailPrefix) {
        let id = String(notification.dropFirst(mailPrefix.count))
        guard UUID(uuidString: id) != nil else { return nil }
        self = .mailDraft(id: id.lowercased())
        return
      }
      let prefixes = [
        "chatThreadMessageCreated:",
        "chatThreadDetailChanged:",
        "chatThreadUsageChanged:"
      ]
      guard let prefix = prefixes.first(where: { notification.hasPrefix($0) }) else { return nil }
      let id = String(notification.dropFirst(prefix.count))
      guard UUID(uuidString: id) != nil else { return nil }
      switch prefix {
      case prefixes[0]: self = .history(threadID: id)
      case prefixes[1]: self = .detail(threadID: id)
      default: self = .usage(threadID: id)
      }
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

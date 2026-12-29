import Foundation

/// The renderer may request native UI, never a URL, file path, shell command or grant.
public struct DesktopChatRequest: Decodable, Sendable {
  public enum Action: String, Decodable, Sendable {
    case permissions, chrome, logs, settings, updates, online, offline, desktop, terminal, agent
    case keepAwake, allowSleep, accessMenu, enableAccessibility, enableScreenRecording
    case accessibilitySettings, recordingSettings, installChrome, renameProfile, stopProfile, stopAllProfiles
    case confirmWorkspace, confirmSignOut, confirmSync
  }

  public let action: Action
  public let profileId: String?
  public let connectionId: String?
  public let agentName: String?
  public let sessionId: String?

  public static func parse(_ line: String) -> Self? {
    guard line.utf8.count <= 256,
      let request = try? JSONDecoder().decode(Self.self, from: Data(line.utf8))
    else { return nil }
    if request.action == .renameProfile || request.action == .stopProfile {
      guard let profile = request.profileId, UUID(uuidString: profile) != nil else { return nil }
    } else if request.profileId != nil {
      return nil
    }
    if let session = request.sessionId {
      guard request.action == .terminal, UUID(uuidString: session) != nil else { return nil }
    }
    if request.action == .agent {
      guard let name = request.agentName,
        name.wholeMatch(of: /[a-z][a-z0-9_-]{0,31}/) != nil,
        name.wholeMatch(of: /t[0-9]+/) == nil
      else { return nil }
    } else if request.agentName != nil {
      return nil
    }
    switch request.action {
    case .desktop, .terminal, .agent:
      guard let id = request.connectionId, UUID(uuidString: id) != nil else { return nil }
    default:
      guard request.connectionId == nil else { return nil }
    }
    return request
  }
}

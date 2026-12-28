import Foundation

/// The renderer may request native UI, never a URL, file path, shell command or grant.
public struct DesktopChatRequest: Decodable, Sendable {
  public enum Action: String, Decodable, Sendable {
    case permissions, chrome, logs, settings, updates, online, offline, desktop, terminal
  }

  public let action: Action
  public let connectionId: String?
  public let sessionId: String?

  public static func parse(_ line: String) -> Self? {
    guard line.utf8.count <= 256,
      let request = try? JSONDecoder().decode(Self.self, from: Data(line.utf8))
    else { return nil }
    if let session = request.sessionId {
      guard request.action == .terminal, UUID(uuidString: session) != nil else { return nil }
    }
    switch request.action {
    case .desktop, .terminal:
      guard let id = request.connectionId, UUID(uuidString: id) != nil else { return nil }
    default:
      guard request.connectionId == nil else { return nil }
    }
    return request
  }
}

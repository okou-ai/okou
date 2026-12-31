import Foundation

public struct ChatConnectorTarget: Codable, Equatable, Sendable {
  public let kind: String
  public let connectorSlug: String?
  public let customConnectorId: String?
  public var query: [URLQueryItem] {
    [URLQueryItem(name: "kind", value: kind)]
      + (connectorSlug.map { [URLQueryItem(name: "connectorSlug", value: $0)] } ?? [])
      + (customConnectorId.map { [URLQueryItem(name: "customConnectorId", value: $0)] } ?? [])
  }
  public static func builtin(_ slug: String) -> Self {
    Self(kind: "builtin", connectorSlug: slug, customConnectorId: nil)
  }
  public static func custom(_ id: String) -> Self {
    Self(kind: "custom", connectorSlug: nil, customConnectorId: id.lowercased())
  }
}

public struct ChatConnectorAction: Equatable, Sendable, Identifiable {
  public let id: String
  public let target: ChatConnectorTarget
  public let connectionID: String?
  public let threadID: String?

  public static func configuration(
    target: ChatConnectorTarget, threadID: String?, connectionID: String? = nil
  ) -> Self {
    Self(id: UUID().uuidString, target: target, connectionID: connectionID, threadID: threadID)
  }

  public func confirming(accountID: String?) -> Self {
    Self(id: id, target: target, connectionID: accountID ?? connectionID, threadID: threadID)
  }
}

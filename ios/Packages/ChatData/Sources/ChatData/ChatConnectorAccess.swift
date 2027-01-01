import Foundation

public struct ChatConnectorAccountPolicy: Decodable, Sendable {
  public let connectionId: String
  public let enabled: Bool
  public let expiresAt: Date?
}

public enum ChatConnectorAccountPolicyChoice: String, Encodable, Sendable {
  case allowAlways = "allow-always"
  case allowHour = "allow-1h"
  case allowDay = "allow-24h"
  case allowWeek = "allow-7d"
  case deny
}

public struct ChatConnectorAccess: Decodable, Sendable {
  public struct Account: Decodable, Identifiable, Sendable {
    public let connectionId: String
    public let displayName: String?
    public let enabled: Bool
    public var id: String { connectionId }
  }
  public let target: ChatConnectorTarget
  public let accounts: [Account]
  public var available: Bool { accounts.contains(where: \.enabled) }
  public var enabledCount: Int { accounts.filter(\.enabled).count }

}

extension ChatComposerAccess {
  public func accountPolicies(target: ChatConnectorTarget) async throws
    -> [ChatConnectorAccountPolicy]
  {
    if let slug = target.connectorSlug {
      guard let directory = try await localConnectors() else {
        throw APIClientError.invalidResponse
      }
      let now = Date()
      return directory.accounts(for: slug).map {
        ChatConnectorAccountPolicy(
          connectionId: $0.id, enabled: $0.enabled(at: now),
          expiresAt: $0.chatAccessExpiresAt)
      }
    }
    return try await client.request("/api/connector-account-access/policies", query: target.query)
  }

  public func setAccountPolicy(
    target: ChatConnectorTarget, connectionID: String, policy: ChatConnectorAccountPolicyChoice
  ) async throws {
    struct Body: Encodable {
      let target: ChatConnectorTarget
      let policy: ChatConnectorAccountPolicyChoice
    }
    if policy != .deny { try await client.reverify() }
    let result: ChatConnectorAccountPolicy = try await client.request(
      "/api/connector-account-access/\(connectionID)/policy", method: "PUT",
      body: JSONEncoder().encode(Body(target: target, policy: policy)))
    guard result.connectionId == connectionID else { throw APIClientError.invalidResponse }
    if target.connectorSlug != nil { await sync?.invalidateConnectors() }
  }

}

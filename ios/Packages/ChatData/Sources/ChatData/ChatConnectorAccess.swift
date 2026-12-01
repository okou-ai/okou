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
    public let isDefault: Bool
    public let enabled: Bool
    public var id: String { connectionId }
  }
  public let target: ChatConnectorTarget
  public let accounts: [Account]
  public let currentConnectionId: String?
  public let available: Bool
  public var enabledCount: Int { accounts.filter(\.enabled).count }

}

extension ChatComposerAccess {
  public func accountPolicies(target: ChatConnectorTarget) async throws
    -> [ChatConnectorAccountPolicy]
  {
    try await client.request("/api/connector-account-access/policies", query: target.query)
  }

  public func setAccountPolicy(
    target: ChatConnectorTarget, connectionID: String, policy: ChatConnectorAccountPolicyChoice
  ) async throws {
    struct Body: Encodable {
      let target: ChatConnectorTarget
      let policy: ChatConnectorAccountPolicyChoice
    }
    let result: ChatConnectorAccountPolicy = try await client.request(
      "/api/connector-account-access/\(connectionID)/policy", method: "PUT",
      body: JSONEncoder().encode(Body(target: target, policy: policy)))
    guard result.connectionId == connectionID else { throw APIClientError.invalidResponse }
  }

  public func connectorAccess(
    target: ChatConnectorTarget, threadID: String?
  ) async throws -> ChatConnectorAccess {
    if let threadID {
      let value: ChatConnectorAccess = try await client.request(
        "/api/chat-threads/\(threadID)/connector-access", query: target.query)
      guard value.target == target else { throw APIClientError.invalidResponse }
      return value
    }
    return try await scopedOverview(target: target)
  }

  private func scopedOverview(target: ChatConnectorTarget) async throws -> ChatConnectorAccess {
    struct Entry: Decodable, Sendable {
      let target: ChatConnectorTarget
      let accounts: [ChatConnectorAccess.Account]
      let currentConnectionId: String?
    }
    struct Response: Decodable, Sendable { let connector: Entry? }
    let response: Response = try await client.request(
      "/api/chat-connector-overview/target", query: target.query)
    if let entry = response.connector {
      guard entry.target == target else { throw APIClientError.invalidResponse }
      return ChatConnectorAccess(
        target: target, accounts: entry.accounts, currentConnectionId: entry.currentConnectionId,
        available: entry.currentConnectionId != nil)
    }
    return ChatConnectorAccess(
      target: target, accounts: [], currentConnectionId: nil, available: false)
  }

  public func setCurrentAccount(
    target: ChatConnectorTarget, connectionID: String, threadID: String
  ) async throws {
    try await client.data(
      "/api/chat-threads/\(threadID)/connector-current", method: "PUT",
      body: JSONEncoder().encode(ChatConnectorSelection(target: target, connectionId: connectionID))
    )
  }
}

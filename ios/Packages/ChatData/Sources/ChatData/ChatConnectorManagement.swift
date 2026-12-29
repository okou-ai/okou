import Foundation

public struct ChatConnectorDeletionImpact: Decodable, Sendable {
  public let connectionId: String
  public let explicitSelectionCount: Int
  public let hasSibling: Bool
}

public enum ChatConnectorConfirmationIcon: Sendable {
  case catalog(ChatConnectorIcon)
  case customPNG(Data)
}

extension ChatComposerAccess {
  public func catalogConnector(slug: String) async throws -> ChatCatalogConnector {
    struct Response: Decodable, Sendable { let connector: ChatCatalogConnector }
    let result: Response = try await client.request("/api/connector-catalog/\(slug)")
    guard result.connector.slug == slug else { throw APIClientError.invalidResponse }
    return result.connector
  }

  /// The link identifies an existing attempt. Only its inspected target can name the connector.
  public func confirmationIcon(attemptID: String) async throws -> ChatConnectorConfirmationIcon? {
    struct Body: Encodable {
      let oauthAttemptId: String
      let selections: [ChatConnectorSelection] = []
    }
    struct Pending: Decodable, Sendable { let target: ChatConnectorTarget }
    struct Response: Decodable, Sendable { let pendingAuthorization: Pending? }
    let response: Response = try await client.request(
      "/api/connector-accounts/inspect", method: "POST",
      body: JSONEncoder().encode(Body(oauthAttemptId: attemptID)))
    try Task.checkCancellation()
    guard let target = response.pendingAuthorization?.target else { return nil }
    if target.kind == "builtin", let slug = target.connectorSlug,
      slug.range(of: "^[a-z0-9][a-z0-9-]*$", options: .regularExpression) != nil
    {
      let item = try await catalogConnector(slug: slug)
      return item.icon.map(ChatConnectorConfirmationIcon.catalog)
    }
    guard target.kind == "custom", let id = target.customConnectorId, UUID(uuidString: id) != nil
    else { return nil }
    struct Custom: Decodable, Sendable {
      let id: String
      let iconDataUrl: String?
    }
    let connector: Custom = try await client.request("/api/custom-connectors/\(id)")
    // Private logos are bounded PNG data URLs. Never resolve them through the public logo cache.
    let prefix = "data:image/png;base64,"
    guard connector.id.lowercased() == id.lowercased(), let url = connector.iconDataUrl,
      url.hasPrefix(prefix), let data = Data(base64Encoded: String(url.dropFirst(prefix.count))),
      data.count <= 128 * 1024, data.starts(with: [137, 80, 78, 71, 13, 10, 26, 10])
    else { return nil }
    return .customPNG(data)
  }

  /// Fetch the visible rows and their saved account identities together.
  public func managedConnectorOverview() async throws -> [ChatComposerConnector] {
    try await connectors().filter { $0.target.kind == "builtin" }
  }

  /// Inspect every saved account, including accounts disabled by default.
  public func reconnectAccountIDs(for overview: [ChatComposerConnector]) async throws
    -> Set<String>
  {
    struct Inspection: Decodable, Sendable {
      let kind: String
      let connectionId: String
      let target: ChatConnectorTarget
      let connectionStatus: String?
    }
    struct Body: Encodable { let selections: [ChatConnectorSelection] }
    struct Response: Decodable, Sendable { let results: [Inspection] }
    let selections = overview.flatMap { connector in
      connector.access.accounts.map {
        ChatConnectorSelection(target: connector.target, connectionId: $0.connectionId)
      }
    }
    var reconnect = Set<String>()
    for offset in stride(from: 0, to: selections.count, by: 256) {
      let batch = Array(selections[offset..<min(offset + 256, selections.count)])
      let result: Response = try await client.request(
        "/api/connector-accounts/inspect", method: "POST",
        body: JSONEncoder().encode(Body(selections: batch)))
      guard result.results.count == batch.count,
        Set(result.results.map(\.connectionId)).count == batch.count,
        result.results.allSatisfy({ item in
          batch.contains { $0.connectionId == item.connectionId && $0.target == item.target }
            && (item.kind == "unavailable"
              || (item.kind == "available" && item.connectionStatus != nil))
        })
      else { throw APIClientError.invalidResponse }
      reconnect.formUnion(
        result.results.filter {
          $0.kind == "available" && $0.connectionStatus == "reconnect-required"
        }.map(\.connectionId))
    }
    return reconnect
  }

  public func renameAccount(
    target: ChatConnectorTarget, connectionID: String, displayName: String?
  ) async throws {
    struct Body: Encodable {
      let target: ChatConnectorTarget
      let displayName: String?
      enum CodingKeys: CodingKey { case target, displayName }
      func encode(to encoder: any Encoder) throws {
        var values = encoder.container(keyedBy: CodingKeys.self)
        try values.encode(target, forKey: .target)
        try values.encode(displayName, forKey: .displayName)
      }
    }
    let result: ChatConnectorAccount = try await client.request(
      "/api/connector-accounts/\(connectionID)", method: "PATCH",
      body: JSONEncoder().encode(Body(target: target, displayName: displayName)))
    guard result.id == connectionID, result.target == target else {
      throw APIClientError.invalidResponse
    }
  }

  public func deletionImpact(target: ChatConnectorTarget, connectionID: String) async throws
    -> ChatConnectorDeletionImpact
  {
    let result: ChatConnectorDeletionImpact = try await client.request(
      "/api/connector-accounts/\(connectionID)/deletion-impact", query: target.query)
    guard result.connectionId == connectionID else { throw APIClientError.invalidResponse }
    return result
  }

  public func disconnectAccount(target: ChatConnectorTarget, connectionID: String) async throws {
    struct Body: Encodable { let target: ChatConnectorTarget }
    struct Response: Decodable, Sendable { let deletedConnectionId: String }
    let result: Response = try await client.request(
      "/api/connector-accounts/\(connectionID)", method: "DELETE",
      body: JSONEncoder().encode(Body(target: target)))
    guard result.deletedConnectionId == connectionID else { throw APIClientError.invalidResponse }
  }
}

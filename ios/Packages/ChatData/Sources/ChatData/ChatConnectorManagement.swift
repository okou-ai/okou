import Foundation

public struct ChatConnectorDeletionImpact: Decodable, Sendable {
  public let connectionId: String
  public let explicitSelectionCount: Int
  public let hasSibling: Bool
}

extension ChatComposerAccess {
  public func catalogConnector(slug: String) async throws -> ChatCatalogConnector {
    struct Response: Decodable, Sendable { let connector: ChatCatalogConnector }
    let result: Response = try await client.request("/api/connector-catalog/\(slug)")
    guard result.connector.slug == slug else { throw APIClientError.invalidResponse }
    return result.connector
  }

  /// Fetch the visible rows and their saved account identities together.
  public func managedConnectorOverview() async throws -> [ChatComposerConnector] {
    let directory = try await localConnectors()
    do {
      return try await overview(directory: directory).filter { $0.target.kind == "builtin" }
    } catch let error as URLError where error.code == .notConnectedToInternet {
      guard let directory else { throw error }
      // Offline identities are display only. Do not infer current permissions or branding.
      return Set(directory.accounts.upserts.map(\.connectorSlug)).sorted().map { slug in
        let target = ChatConnectorTarget.builtin(slug)
        let accounts = directory.accounts(for: slug).map {
          ChatConnectorAccess.Account(
            connectionId: $0.id, displayName: $0.displayName, enabled: false)
        }
        return ChatComposerConnector(
          target: target, label: slug, hasPermissions: false, icon: nil,
          access: ChatConnectorAccess(target: target, accounts: accounts))
      }
    }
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
    if target.connectorSlug != nil { await sync?.invalidateConnectors() }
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
    if target.connectorSlug != nil { await sync?.invalidateConnectors() }
  }
}

extension ChatComposerAccess {
  /// Search and page the local identities, inspecting only these IDs for current setup.
  func checkedAccounts(
    _ directory: MemberConnectorDirectory, slug: String, search: String, cursor: String?
  ) async throws -> ChatConnectorAccounts? {
    let accounts = directory.accounts(for: slug)
    let matches = accounts.reversed().filter { account in
      search.isEmpty
        || [
          account.id, account.displayName, account.externalEmail, account.externalUsername,
          account.externalId
        ]
        .contains { $0?.localizedCaseInsensitiveContains(search) == true }
    }
    let start: Int
    if let cursor, !cursor.isEmpty {
      guard let anchor = matches.firstIndex(where: { $0.id == cursor }) else {
        throw APIClientError.invalidResponse
      }
      start = anchor + 1
    } else {
      start = 0
    }
    let page = Array(matches.dropFirst(start).prefix(50))
    let primary = accounts.first(where: \.isDefault)
    var selected = page
    if let primary, !page.contains(where: { $0.id == primary.id }) { selected.append(primary) }
    let target = ChatConnectorTarget.builtin(slug)
    struct Body: Encodable { let selections: [ChatConnectorSelection] }
    struct Result: Decodable, Sendable {
      struct Setup: Decodable, Sendable { let scopeMismatch: Bool? }
      let connectionId: String
      let target: ChatConnectorTarget
      let kind: String
      let authMethod: String?
      let connectionStatus: String?
      let reconnectReason: String?
      let missingRequiredFields: [String]?
      let setup: Setup?
    }
    struct Response: Decodable, Sendable { let results: [Result] }
    var checked: [String: ChatConnectorAccount] = [:]
    if !selected.isEmpty {
      let response: Response = try await client.request(
        "/api/connector-accounts/inspect", method: "POST",
        query: [URLQueryItem(name: "includeSetup", value: "true")],
        body: JSONEncoder().encode(
          Body(
            selections: selected.map {
              ChatConnectorSelection(target: target, connectionId: $0.id)
            })))
      guard response.results.count == selected.count else { throw APIClientError.invalidResponse }
      for (row, check) in zip(selected, response.results) {
        guard check.connectionId == row.id, check.target == target else {
          throw APIClientError.invalidResponse
        }
        if check.kind == "unavailable" { continue }
        guard check.kind == "available", let method = check.authMethod,
          let status = check.connectionStatus
        else {
          throw APIClientError.invalidResponse
        }
        guard let setup = check.setup else {
          if cursor == nil { return nil }
          throw APIClientError.invalidResponse
        }
        checked[row.id] = ChatConnectorAccount(
          id: row.id, target: target, authMethod: method,
          displayName: row.displayName, externalEmail: row.externalEmail,
          externalUsername: row.externalUsername, externalId: row.externalId,
          connectionStatus: status, scopeMismatch: setup.scopeMismatch,
          reconnectReason: check.reconnectReason, missingRequiredFields: check.missingRequiredFields
        )
      }
    }
    return ChatConnectorAccounts(
      connections: page.compactMap { checked[$0.id] },
      nextCursor: start + page.count < matches.count ? page.last?.id : nil,
      defaultConnection: primary.flatMap { checked[$0.id] })
  }
}

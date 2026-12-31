import ChatDomain
import Foundation

/// The access fields captured by earlier versions for a pending send.
public struct ChatComputerAccess: Codable, Equatable, Sendable {
  let computerUseHostId: String?
  let cloudBrowserEnabled: Bool
}

public struct ChatConnectorSelection: Codable, Equatable, Sendable {
  public let target: ChatConnectorTarget
  public let connectionId: String
  public init(target: ChatConnectorTarget, connectionId: String) {
    self.target = target
    self.connectionId = connectionId
  }
}

public struct ChatComposerConnector: Identifiable, Sendable {
  public let target: ChatConnectorTarget
  public let label: String
  public let hasPermissions: Bool
  /// The partner's own logo; custom connectors have none.
  public var icon: ChatConnectorIcon?
  public var access: ChatConnectorAccess
  public var id: String { target.key }
}

/// A connector logo as the catalog publishes it: an https image, inverted in dark mode
/// when it is a single-colour mark, optionally scaled inside its square slot.
public struct ChatConnectorIcon: Decodable, Equatable, Sendable {
  public let url: URL
  public let invertInDarkMode: Bool
  public let scale: Double?
}

extension ChatConnectorTarget {
  public var key: String { kind + ":" + (connectorSlug ?? customConnectorId ?? "") }
}

public struct ChatRemotesOverview: Decodable, Sendable {
  public let cloudBrowserAvailable: Bool
}

public struct ChatConnectorAccounts: Decodable, Sendable {
  public let connections: [ChatConnectorAccount]
  public let nextCursor: String?
  public let defaultConnection: ChatConnectorAccount?

  private enum CodingKeys: String, CodingKey { case connections, nextCursor, defaultConnection }

  init(
    connections: [ChatConnectorAccount], nextCursor: String?,
    defaultConnection: ChatConnectorAccount?
  ) {
    self.connections = connections
    self.nextCursor = nextCursor
    self.defaultConnection = defaultConnection
  }

  public init(from decoder: any Decoder) throws {
    let values = try decoder.container(keyedBy: CodingKeys.self)
    connections = try values.decode([ChatConnectorAccount].self, forKey: .connections)
    nextCursor = try values.decode(String?.self, forKey: .nextCursor)
    defaultConnection = try values.decode(ChatConnectorAccount?.self, forKey: .defaultConnection)
  }
}

/// User-session controls for accounts and access in the composer.
public struct ChatComposerAccess: Sendable {
  let client: APIClient
  let sync: ChatSync?
  private let localSyncEnabled: @MainActor @Sendable () async throws -> Bool
  public init(
    client: APIClient, sync: ChatSync? = nil,
    localSyncEnabled: @escaping @MainActor @Sendable () async throws -> Bool = { false }
  ) {
    self.client = client
    self.sync = sync
    self.localSyncEnabled = localSyncEnabled
  }

  @discardableResult
  public func refreshDirectory() async throws -> Bool {
    guard let sync, try await localSyncEnabled() else { return false }
    return try await sync.refreshConnectorDirectory()
  }

  func localConnectors() async throws -> MemberConnectorDirectory? {
    guard let sync, try await localSyncEnabled() else { return nil }
    return try await sync.localConnectors(for: client.member)
  }

  public func connectors() async throws -> [ChatComposerConnector] {
    try await overview(directory: localConnectors())
  }

  func overview(directory: MemberConnectorDirectory?) async throws -> [ChatComposerConnector] {
    struct Entry: Decodable, Sendable {
      let target: ChatConnectorTarget
      let label: String
      let icon: ChatConnectorIcon?
      let hasPermissions: Bool
      let accounts: [ChatConnectorAccess.Account]
    }
    let entries: [Entry]
    if let directory {
      let slugs = Set(directory.accounts.upserts.map(\.connectorSlug)).sorted()
      do {
        entries = try await client.request(
          "/api/connector-account-access",
          query: [
            URLQueryItem(name: "directorySlugs", value: slugs.joined(separator: ","))
          ])
      } catch let error as APIClientError where error.statusCode == 400 {
        // Pre-directory servers accept only an empty query.
        entries = try await client.request("/api/connector-account-access")
      }
    } else {
      entries = try await client.request("/api/connector-account-access")
    }
    let now = Date()
    return entries.compactMap { entry in
      let accounts: [ChatConnectorAccess.Account]
      if let directory, let slug = entry.target.connectorSlug {
        accounts = directory.accounts(for: slug).map {
          ChatConnectorAccess.Account(
            connectionId: $0.id, displayName: $0.displayName, enabled: $0.enabled(at: now))
        }
        guard !accounts.isEmpty else { return nil }
      } else {
        accounts = entry.accounts
      }
      let access = ChatConnectorAccess(target: entry.target, accounts: accounts)
      return ChatComposerConnector(
        target: entry.target, label: entry.label, hasPermissions: entry.hasPermissions,
        icon: entry.icon,
        access: access)
    }
  }

  public func remotes() async throws -> ChatRemotesOverview {
    try await client.request("/api/remotes/overview")
  }

  public func accounts(
    target: ChatConnectorTarget, search: String = "", cursor: String? = nil
  ) async throws -> ChatConnectorAccounts {
    var query = target.query + [URLQueryItem(name: "limit", value: "50")]
    if target.connectorSlug != nil {
      query.append(URLQueryItem(name: "includeScopeMismatch", value: "true"))
    }
    let term = String(search.unicodeScalars.drop(while: CharacterSet.ecmaScriptWhitespace.contains))
    if let slug = target.connectorSlug, let directory = try await localConnectors(),
      let page = try await checkedAccounts(directory, slug: slug, search: term, cursor: cursor)
    {
      return page
    }
    if !term.isEmpty { query.append(URLQueryItem(name: "search", value: term)) }
    if let cursor, !cursor.isEmpty { query.append(URLQueryItem(name: "cursor", value: cursor)) }
    let response: ChatConnectorAccounts = try await client.request(
      "/api/connector-accounts/connections", query: query)
    guard response.connections.allSatisfy({ $0.target == target }),
      response.defaultConnection.map({ $0.target == target }) ?? true
    else {
      throw APIClientError.invalidResponse
    }
    return response
  }
}

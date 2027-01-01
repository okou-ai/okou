import ChatDomain
import Foundation

/// Store raw deadlines. Eligibility is a display projection at read time.
struct MemberConnectorDirectory: Codable, Sendable {
  struct Account: Codable, Sendable, Identifiable {
    let id: String
    let connectorSlug: String
    let displayName: String?
    let externalEmail: String?
    let externalUsername: String?
    let externalId: String?
    let isDefault: Bool
    let chatAccessAllowed: Bool
    let chatAccessExpiresAt: Date?
    let createdAt: String

    func enabled(at date: Date) -> Bool {
      chatAccessAllowed && (chatAccessExpiresAt.map { $0 > date } ?? true)
    }
  }

  struct Grant: Codable, Sendable, Identifiable {
    let id: String
    let connectorSlug: String
    let permission: String
    let action: ChatPermissionAction.Action
    let expiresAt: Date?
  }

  struct Changes<Row: Codable & Sendable & Identifiable>: Codable, Sendable where Row.ID == String {
    let throughSeq: Int64
    let reset: Bool
    let deletes: [String]
    let upserts: [Row]

    func applying(to previous: Self?, requested: Int64?) throws -> Self {
      guard throughSeq >= 0, reset || (requested != nil && previous != nil) else {
        throw APIClientError.invalidResponse
      }
      if let previous, previous.throughSeq != requested, previous.throughSeq >= throughSeq {
        return previous
      }
      if reset { return self }
      guard let requested, throughSeq >= requested else { throw APIClientError.invalidResponse }
      var rows: [String: Row] = [:]
      for row in previous?.upserts ?? [] { rows[row.id] = row }
      for id in deletes { rows[id] = nil }
      for row in upserts { rows[row.id] = row }
      return Self(throughSeq: throughSeq, reset: true, deletes: [], upserts: Array(rows.values))
    }
  }

  let userId: String
  let orgId: String
  let accounts: Changes<Account>
  let permissions: Changes<Grant>

  func accounts(for slug: String) -> [Account] {
    accounts.upserts.filter { $0.connectorSlug == slug }.sorted {
      ($0.createdAt, $0.id) < ($1.createdAt, $1.id)
    }
  }

  func grants(for slug: String) -> [ChatPermissionRule] {
    guard accounts.upserts.contains(where: { $0.connectorSlug == slug }) else { return [] }
    let now = Date()
    return permissions.upserts.filter {
      $0.connectorSlug == slug && ($0.expiresAt.map { $0 > now } ?? true)
    }.map {
      ChatPermissionRule(
        connectorSlug: slug, permission: $0.permission, action: $0.action,
        expiresAt: $0.expiresAt)
    }
  }
}

extension ChatSync {
  func storedConnectors() async throws -> MemberConnectorDirectory? {
    guard let member = client.member else { return nil }
    if connectorDirectory == nil, let saved = try await cache?.loadConnectorDirectory(),
      saved.userId == member.userID, saved.orgId == member.workspaceID, connectorDirectory == nil
    {
      try Task.checkCancellation()
      connectorDirectory = saved
    }
    return connectorDirectory
  }

  func invalidateConnectors() { connectorRevision += 1 }

  func localConnectors(for member: WorkspaceMemberID?) async throws -> MemberConnectorDirectory? {
    guard let member, member == client.member else { return nil }
    let stored = try await storedConnectors()
    if stored == nil || connectorRevision != loadedConnectorRevision {
      try await refreshConnectorDirectory()
    }
    return connectorDirectory
  }

  /// True when an already displayed checkpoint was replaced.
  @discardableResult
  public func refreshConnectorDirectory() async throws -> Bool {
    let revision = connectorRevision
    if let reading = connectorRead, reading.revision == revision {
      let changed = try await reading.task.value
      try Task.checkCancellation()
      return changed
    }
    let task = Task {
      do {
        return try await readConnectorDirectory(revision: revision)
      } catch let error as APIClientError where [401, 403].contains(error.statusCode ?? 0) {
        if revision == connectorRevision {
          connectorDirectory = nil
          try await cache?.saveConnectorDirectory(nil)
        }
        throw error
      }
    }
    connectorRead = (revision, task)
    defer { if connectorRead?.revision == revision { connectorRead = nil } }
    let changed = try await task.value
    try Task.checkCancellation()
    return changed
  }

  private func readConnectorDirectory(revision: Int) async throws -> Bool {
    let frontier = pendingConnectorsFrontier
    pendingConnectorsFrontier = nil
    guard let member = client.member else { return false }
    let base = try await storedConnectors()
    if let frontier, frontier.accounts.action == .upToDate,
      frontier.permissions.action == .upToDate, base != nil
    {
      loadedConnectorRevision = max(revision, loadedConnectorRevision)
      return false
    }
    let query =
      base.map {
        [
          URLQueryItem(name: "accountsSince", value: String($0.accounts.throughSeq)),
          URLQueryItem(name: "permissionsSince", value: String($0.permissions.throughSeq))
        ]
      } ?? []
    let page: MemberConnectorDirectory = try await client.request(
      "/api/connector-sync", query: query)
    try Task.checkCancellation()
    guard page.userId == member.userID, page.orgId == member.workspaceID else {
      throw APIClientError.invalidResponse
    }
    guard revision == connectorRevision else { throw CancellationError() }
    let current = connectorDirectory
    let next = try MemberConnectorDirectory(
      userId: page.userId, orgId: page.orgId,
      accounts: page.accounts.applying(to: current?.accounts, requested: base?.accounts.throughSeq),
      permissions: page.permissions.applying(
        to: current?.permissions, requested: base?.permissions.throughSeq))
    loadedConnectorRevision = max(revision, loadedConnectorRevision)
    guard
      current?.accounts.throughSeq != next.accounts.throughSeq
        || current?.permissions.throughSeq != next.permissions.throughSeq
    else { return false }
    connectorDirectory = next
    try await cache?.saveConnectorDirectory(next)
    return current != nil
  }
}

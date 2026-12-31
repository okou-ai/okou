import Foundation

/// A saved title has no session, policy or live host information.
public struct SavedComputer: Codable, Identifiable, Equatable, Sendable {
  public let id: UUID
  public let displayName: String
  public let osVersion: String
}

struct ComputerCheckpoint: Codable, Sendable {
  struct Page: Decodable, Sendable {
    let userId: String
    let orgId: String
    let reset: Bool
    let more: Bool
    let throughSeq: Int64
    let upserts: [SavedComputer]
    let deletes: [UUID]
  }

  let userId: String
  let orgId: String
  let throughSeq: Int64
  let rows: [UUID: SavedComputer]

  var computers: [SavedComputer] {
    rows.values.sorted {
      $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending
    }
  }

  func belongs(to member: WorkspaceMemberID) -> Bool {
    userId == member.userID && orgId == member.workspaceID && throughSeq >= 0
  }

  static func applying(_ page: Page, to previous: Self?, for member: WorkspaceMemberID) throws
    -> Self
  {
    guard page.userId == member.userID, page.orgId == member.workspaceID, page.throughSeq >= 0,
      previous?.belongs(to: member) != false, !(page.more && page.reset)
    else { throw APIClientError.invalidResponse }
    if !page.reset {
      guard let previous, page.throughSeq >= previous.throughSeq else {
        throw APIClientError.invalidResponse
      }
      if page.throughSeq == previous.throughSeq {
        guard !page.more, page.upserts.isEmpty, page.deletes.isEmpty else {
          throw APIClientError.invalidResponse
        }
        return previous
      }
    }
    var rows = page.reset ? [:] : previous?.rows ?? [:]
    for id in page.deletes { rows[id] = nil }
    for row in page.upserts { rows[row.id] = row }
    return Self(userId: page.userId, orgId: page.orgId, throughSeq: page.throughSeq, rows: rows)
  }
}

extension ChatSync {
  public func cachedComputers() async throws -> [SavedComputer] {
    guard let member = client.member, let saved = try await cache?.loadComputers(),
      saved.belongs(to: member)
    else { return [] }
    return saved.computers
  }

  public func refreshComputers() async throws -> [SavedComputer] {
    guard let member = client.member else { return [] }
    let saved = try await cache?.loadComputers()
    var checkpoint = saved?.belongs(to: member) == true ? saved : nil
    while true {
      try Task.checkCancellation()
      let query =
        checkpoint.map { [URLQueryItem(name: "since", value: String($0.throughSeq))] } ?? []
      let page: ComputerCheckpoint.Page = try await client.request(
        "/api/remote-devices/sync", query: query)
      try Task.checkCancellation()
      let next = try ComputerCheckpoint.applying(page, to: checkpoint, for: member)
      if !page.more {
        if page.reset || saved?.throughSeq != next.throughSeq {
          try await cache?.saveComputers(next)
        }
        return next.computers
      }
      checkpoint = next
    }
  }

  public func forgetComputers() async throws {
    try await cache?.saveComputers(nil)
  }
}

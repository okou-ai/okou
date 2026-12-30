import Foundation

/// One confirmed owner checkpoint in the workspace's ChatCache.
struct ArtifactDirectory: Codable, Sendable {
  struct Row: Codable, Sendable {
    let artifact: ChatSearchArtifact
    let threadId: String?
  }

  struct Page: Decodable, Sendable {
    let userId: String
    let orgId: String
    let reset: Bool
    let throughSeq: Int64
    let more: Bool
    let upserts: [Row]
    let deletes: [String]
  }

  let userId: String
  let orgId: String
  let throughSeq: Int64
  let rows: [String: Row]

  func belongs(to member: WorkspaceMemberID) -> Bool {
    userId == member.userID && orgId == member.workspaceID
  }

  static func applying(_ page: Page, to previous: Self?, for member: WorkspaceMemberID) throws
    -> Self
  {
    guard page.userId == member.userID, page.orgId == member.workspaceID, page.throughSeq >= 0,
      previous?.belongs(to: member) != false
    else { throw URLError(.badServerResponse) }
    if !page.reset {
      guard let previous, page.throughSeq >= previous.throughSeq else {
        throw URLError(.badServerResponse)
      }
      if page.throughSeq == previous.throughSeq {
        guard !page.more && page.upserts.isEmpty && page.deletes.isEmpty else {
          throw URLError(.badServerResponse)
        }
        return previous
      }
    }
    var rows = page.reset ? [:] : previous?.rows ?? [:]
    for id in page.deletes { rows[id] = nil }
    for row in page.upserts { rows[row.artifact.id] = row }
    return Self(userId: page.userId, orgId: page.orgId, throughSeq: page.throughSeq, rows: rows)
  }

  var searchable: [ChatSearchArtifact] {
    rows.values.map(\.artifact).filter { $0.kind != "shared-thread" }.sorted {
      ($0.createdAt ?? "", $0.id) > ($1.createdAt ?? "", $1.id)
    }
  }
}

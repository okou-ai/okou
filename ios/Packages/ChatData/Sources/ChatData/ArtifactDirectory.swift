import ChatDomain
import Foundation

/// One confirmed owner checkpoint in the workspace's ChatCache.
struct ArtifactDirectory: Codable, Sendable {
  struct Row: Codable, Sendable {
    let artifact: ChatSearchArtifact
    let threadId: String?
  }

  struct Favorites: Codable, Sendable {
    let throughSeq: Int64
    let rows: [String: String]
  }

  struct FavoritePage: Decodable, Sendable {
    struct Relation: Decodable, Sendable {
      let artifactId: String
      let createdAt: String
    }

    let reset: Bool
    let throughSeq: Int64
    let more: Bool
    let upserts: [Relation]
    let deletes: [String]

    func applying(to previous: Favorites?) throws -> Favorites {
      guard throughSeq >= 0 else { throw URLError(.badServerResponse) }
      if !reset {
        guard let previous, throughSeq >= previous.throughSeq else {
          throw URLError(.badServerResponse)
        }
        if throughSeq == previous.throughSeq {
          guard !more && upserts.isEmpty && deletes.isEmpty else {
            throw URLError(.badServerResponse)
          }
          return previous
        }
      }
      var rows = reset ? [:] : previous?.rows ?? [:]
      for id in deletes { rows[id] = nil }
      for row in upserts { rows[row.artifactId] = row.createdAt }
      return Favorites(throughSeq: throughSeq, rows: rows)
    }
  }

  struct SnapshotArchive: Decodable, Sendable {
    let userId: String
    let orgId: String
    let throughSeq: Int64
    let rows: [Row]
  }

  struct Page: Decodable, Sendable {
    let userId: String
    let orgId: String
    let reset: Bool
    let throughSeq: Int64
    let more: Bool
    // iOS can require this for opt-in reads after directory-only APIs stop serving
    // and leave the production rollback set. Stored checkpoints upgrade separately.
    let favorites: FavoritePage?
    let upserts: [Row]
    let deletes: [String]
  }

  let userId: String
  let orgId: String
  let throughSeq: Int64
  let rows: [String: Row]
  let favorites: Favorites?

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
      }
    }
    let favorites = try page.favorites?.applying(to: previous?.favorites)
    var rows = page.reset ? [:] : previous?.rows ?? [:]
    for id in page.deletes { rows[id] = nil }
    for row in page.upserts { rows[row.artifact.id] = row }
    return Self(
      userId: page.userId, orgId: page.orgId, throughSeq: page.throughSeq, rows: rows,
      favorites: favorites)
  }
}

/// Search and the composer use the same sorted projection of a confirmed checkpoint.
public struct ArtifactIndex: Equatable, Sendable {
  public let searchable: [ChatSearchArtifact]
  private let threadIDs: [String: String]

  private struct Match {
    let prefix: Bool
    let scope: Int
    let updatedAt: String
    let mention: ChatArtifacts.Mention
  }

  init(_ directory: ArtifactDirectory) {
    // Project onto the owned rows only. A relation has no title or preview authority.
    let artifacts = directory.rows.values.map { row in
      var artifact = row.artifact
      artifact.favoritedAt = directory.favorites?.rows[artifact.id]
      return artifact
    }
    searchable = artifacts.filter { $0.kind != "shared-thread" }.sorted {
      ($0.createdAt ?? "", $0.id) > ($1.createdAt ?? "", $1.id)
    }
    threadIDs = directory.rows.compactMapValues(\.threadId)
  }

  public func mentions(
    keyword: String, threads: [ChatThread], ranked: Bool = false, threadID: String? = nil,
    projectID: String? = nil
  ) -> [ChatArtifacts.Mention] {
    let term = keyword.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    guard term.utf16.count <= 500 else { return [] }
    var visible: [String: ChatThread] = [:]
    for thread in threads where !thread.isHidden { visible[thread.id] = thread }
    let project = if let threadID { visible[threadID]?.projectId } else { projectID }
    // Keep only the best three. Equal ranks retain the directory's creation order.
    var best: [Match] = []
    for artifact in searchable {
      guard let id = threadIDs[artifact.id], let chat = visible[id] else {
        continue
      }
      if ranked {
        switch artifact.category {
        case "document", "presentation", "website", "spreadsheet": break
        default: continue
        }
      }
      let name = artifact.title.lowercased()
      let prefix = term.isEmpty || name.hasPrefix(term)
      guard prefix || name.contains(term) else { continue }
      let scope = id == threadID ? 2 : (project != nil && chat.projectId == project ? 1 : 0)
      let updatedAt = artifact.updatedAt ?? ""
      let index =
        best.firstIndex {
          if $0.prefix != prefix { return prefix }
          return ranked && ($0.scope, $0.updatedAt) < (scope, updatedAt)
        } ?? best.count
      guard index < 3 else { continue }
      let match = ChatArtifacts.Mention(
        id: artifact.id, title: artifact.title, sourceChatThread: .init(title: chat.title))
      best.insert(
        Match(prefix: prefix, scope: scope, updatedAt: updatedAt, mention: match), at: index)
      if best.count > 3 { best.removeLast() }
      if !ranked && best.count == 3 && best[2].prefix { break }
    }
    return best.map { $0.mention }
  }
}

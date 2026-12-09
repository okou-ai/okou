import Foundation

/// A mail draft Okou prepared and left for the user to send ("drafts, not sends").
public struct ChatMailDraft: Decodable, Equatable, Sendable {
  public struct Attachment: Decodable, Equatable, Sendable {
    public let filename: String
    public let size: Int
  }

  public enum Status: String, Decodable, Sendable {
    case draft, sending, sent, deleted
  }

  public let provider: String
  public let from: String
  public let fromName: String?
  public let to: [String]
  public let cc: [String]
  public let bcc: [String]
  public let subject: String
  public let body: String
  public let status: Status
  public let detailAvailable: Bool
  public let accessStatus: String?
  public let attachments: [Attachment]
  public let outlookWebLink: URL?
  public let gmailThreadId: String?

  /// The provider must be reconnected before this draft can be sent.
  public var needsReconnect: Bool { accessStatus == "reconnect" }
}

/// Mail drafts the user reviews together. The stored batch owns its title and members; each
/// member's provider and status are Okou's record when the batch was read, not a provider read.
public struct ChatMailDraftBatch: Decodable, Equatable, Sendable {
  public struct Member: Decodable, Equatable, Sendable {
    public let mailDraftId: String
    public let provider: String?
    public let status: ChatMailDraft.Status?

    private enum CodingKeys: String, CodingKey {
      case mailDraftId, provider, status
    }

    public init(from decoder: Decoder) throws {
      let container = try decoder.container(keyedBy: CodingKeys.self)
      mailDraftId = try container.decode(String.self, forKey: .mailDraftId).lowercased()
      provider = try container.decodeIfPresent(String.self, forKey: .provider)
      // A status this version does not know leaves the member unknown, not the batch unreadable.
      status = try container.decodeIfPresent(String.self, forKey: .status)
        .flatMap(ChatMailDraft.Status.init(rawValue:))
    }
  }

  public let title: String
  public let drafts: [Member]
}

/// A request to run commands on the user's own computer, approved per chat.
public struct ChatShellAuthorization: Decodable, Equatable, Sendable {
  public enum Status: String, Decodable, Sendable {
    case pending, approved, denied, revoked, expired
  }

  public let id: String
  public let chatThreadId: String
  public let computerUseHostId: String
  public let computerName: String
  public let reason: String?
  public let status: Status
  public let approvalBlockedReason: String?
  public let requestExpiresAt: Date
  public let grantExpiresAt: Date?
}

public enum ChatShareAudience: String, Codable, Sendable {
  case `private`, organization, `public`
}

extension APIClient {
  private struct MailDraftEnvelope: Decodable { let mailDraft: ChatMailDraft }

  /// nil when the draft no longer exists.
  public func mailDraft(id: String) async throws -> ChatMailDraft? {
    do {
      let envelope: MailDraftEnvelope = try await request("/api/mail/drafts/\(id)")
      return envelope.mailDraft
    } catch let error as APIClientError where error.statusCode == 404 {
      return nil
    }
  }

  public func sendMailDraft(id: String) async throws -> ChatMailDraft {
    let envelope: MailDraftEnvelope = try await request(
      "/api/mail/drafts/\(id)/send", method: "POST")
    return envelope.mailDraft
  }

  public func discardMailDraft(id: String) async throws {
    try await data("/api/mail/drafts/\(id)", method: "DELETE")
  }

  /// nil when the batch does not exist for the current user.
  public func mailDraftBatch(id: String) async throws -> ChatMailDraftBatch? {
    do {
      let batch: ChatMailDraftBatch = try await request("/api/mail/batches/\(id)")
      return batch
    } catch let error as APIClientError where error.statusCode == 404 {
      return nil
    }
  }

  public func shellAuthorization(id: String) async throws -> ChatShellAuthorization {
    try await request("/api/computer-use/shell/authorizations/\(id)")
  }

  public func approveShellAuthorization(id: String) async throws -> ChatShellAuthorization {
    try await request(
      "/api/computer-use/shell/authorizations/\(id)/approve", method: "POST", body: Data("{}".utf8)
    )
  }

  public func denyShellAuthorization(id: String) async throws -> ChatShellAuthorization {
    try await request(
      "/api/computer-use/shell/authorizations/\(id)/deny", method: "POST", body: Data("{}".utf8))
  }

  public func revokeShellAuthorization(id: String) async throws -> ChatShellAuthorization {
    try await request(
      "/api/computer-use/shell/authorizations/\(id)/revoke", method: "POST", body: Data("{}".utf8)
    )
  }

  /// Shares the given transcript events and returns the share's id; the web serves it at
  /// `/share/threads/<id>`. The id is chosen here so the link can be built at once.
  public func shareThread(
    threadID: String, eventIDs: [String], audience: ChatShareAudience,
    id: String = UUID().uuidString.lowercased()
  ) async throws -> String {
    struct Demand: Encodable {
      let eventIds: [String]
      let id: String
      let audience: ChatShareAudience
    }
    struct Created: Decodable { let id: String }
    let created: Created = try await request(
      "/api/chat-threads/\(threadID)/shared-threads/visibility", method: "POST",
      body: JSONEncoder().encode(Demand(eventIds: eventIDs, id: id, audience: audience)))
    return created.id
  }
}

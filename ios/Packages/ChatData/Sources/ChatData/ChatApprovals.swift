import Foundation

/// A mail draft Okou prepared and left for the user to send ("drafts, not sends").
public struct ChatMailDraft: Decodable, Equatable, Sendable {
  public enum GmailReview: String, Decodable, Sendable {
    case ready, approval, trashing, trashed
  }

  public struct GmailAttachment: Decodable, Equatable, Sendable {
    public let filename: String?
    public let mimeType: String?
  }

  public struct Attachment: Decodable, Equatable, Sendable {
    public let filename: String
    public let size: Int
  }

  public struct InlineImage: Decodable, Equatable, Sendable {
    public let contentId: String
    public let partId: String
    public let alt: String
  }

  public enum Status: String, Decodable, Sendable {
    case draft, queued, sending, sent, deleted
  }

  public enum BounceReason: String, Decodable, Equatable, Sendable {
    case addressNotFound = "address_not_found"
    case domainNotFound = "domain_not_found"
    case mailboxFull = "mailbox_full"
    case rejected
    case sendingLimit = "sending_limit"
    case undeliverable
  }

  public struct Bounce: Decodable, Equatable, Sendable {
    public let recipient: String
    public let reason: BounceReason
    public let bouncedAt: String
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
  public let gmailMessageId: String?
  public let gmailReview: GmailReview?
  public let gmailAttachmentMetadata: [GmailAttachment]?
  public let inlineImages: [InlineImage]?
  public let bounces: [Bounce]?

  /// The provider must be reconnected before this draft can be sent.
  public var needsReconnect: Bool { accessStatus == "reconnect" }

  public var hasBounces: Bool { !(bounces?.isEmpty ?? true) }

  public func withStatus(_ status: Status) -> ChatMailDraft {
    withStatus(status, parts: self)
  }

  public func withStatus(_ status: Status, parts: ChatMailDraft) -> ChatMailDraft {
    ChatMailDraft(
      provider: provider, from: from, fromName: fromName, to: to, cc: cc, bcc: bcc,
      subject: subject, body: body, status: status, detailAvailable: detailAvailable,
      accessStatus: accessStatus, attachments: parts.attachments, outlookWebLink: outlookWebLink,
      gmailThreadId: gmailThreadId, gmailMessageId: gmailMessageId,
      gmailReview: gmailReview, gmailAttachmentMetadata: gmailAttachmentMetadata,
      inlineImages: parts.inlineImages,
      bounces: bounces)
  }
}

/// Verified email headers returned by the streaming batch review endpoint.
public struct ChatMailReviewDraft: Decodable, Equatable, Sendable {
  public let provider: String
  public let to: [String]
  public let cc: [String]
  public let bcc: [String]
  public let subject: String
  public let accessStatus: String?
  public let status: ChatMailDraft.Status
  public let detailAvailable: Bool
  public let bounces: [ChatMailDraft.Bounce]?
  public let gmailReview: ChatMailDraft.GmailReview?
  public let gmailMessageId: String?

  public init(draft: ChatMailDraft) {
    provider = draft.provider
    to = draft.to
    cc = draft.cc
    bcc = draft.bcc
    subject = draft.subject
    accessStatus = draft.accessStatus
    status = draft.status
    detailAvailable = draft.detailAvailable
    bounces = draft.bounces
    gmailReview = draft.gmailReview
    gmailMessageId = draft.gmailReview == nil ? nil : draft.gmailMessageId
  }

  public var needsReconnect: Bool { accessStatus == "reconnect" }

  public var hasBounces: Bool { !(bounces?.isEmpty ?? true) }

  public func withStatus(_ status: ChatMailDraft.Status) -> ChatMailReviewDraft {
    ChatMailReviewDraft(
      provider: provider, to: to, cc: cc, bcc: bcc, subject: subject,
      accessStatus: accessStatus, status: status, detailAvailable: detailAvailable,
      bounces: bounces, gmailReview: gmailReview, gmailMessageId: gmailMessageId)
  }

  private init(
    provider: String, to: [String], cc: [String], bcc: [String], subject: String,
    accessStatus: String?, status: ChatMailDraft.Status, detailAvailable: Bool,
    bounces: [ChatMailDraft.Bounce]?, gmailReview: ChatMailDraft.GmailReview?,
    gmailMessageId: String?
  ) {
    self.provider = provider
    self.to = to
    self.cc = cc
    self.bcc = bcc
    self.subject = subject
    self.accessStatus = accessStatus
    self.status = status
    self.detailAvailable = detailAvailable
    self.bounces = bounces
    self.gmailReview = gmailReview
    self.gmailMessageId = gmailMessageId
  }
}

/// One streamed item from `GET /api/mail/batches/:batchId/review`.
public struct ChatMailReviewItem: Decodable, Equatable, Sendable {
  public let mailDraftId: String
  public let draft: ChatMailReviewDraft?
  public let failed: Bool?
}

/// Per-draft outcome returned by server-side `POST /api/mail/drafts/send`.
public enum ChatMailDraftBatchSendOutcome: String, Decodable, Equatable, Sendable {
  case sent
  case queued
  case sending
  case deleted
  case failed
  case rateLimited = "rate_limited"
  case notStarted = "not_started"
  case skipped
}

/// One item in the `POST /api/mail/drafts/send` response.
public struct ChatMailDraftBatchSendItem: Decodable, Equatable, Sendable {
  public let mailDraftId: String
  public let outcome: ChatMailDraftBatchSendOutcome
  public let mailDraft: ChatMailDraft?
  public let message: String?

  public init(
    mailDraftId: String, outcome: ChatMailDraftBatchSendOutcome,
    mailDraft: ChatMailDraft? = nil, message: String? = nil
  ) {
    self.mailDraftId = mailDraftId
    self.outcome = outcome
    self.mailDraft = mailDraft
    self.message = message
  }
}

/// Mail drafts the user reviews together. The stored batch owns its title and members; each
/// member's provider and status are Okou's record when the batch was read, not a provider read.
public struct ChatMailDraftBatch: Decodable, Equatable, Sendable {
  public struct Member: Decodable, Equatable, Sendable {
    public let mailDraftId: String
    /// nil, like `status`, when the member's draft no longer exists for the user.
    public let provider: String?
    public let status: ChatMailDraft.Status?
    public let bounced: Bool?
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

public enum ChatGmailAction: Sendable {
  case read, send, trash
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

  public func reviewGmailDraft(
    _ action: ChatGmailAction, id: String, draft: ChatMailDraft, answer: ChatGmailAnswer?
  ) async throws -> ChatGmailSendResult {
    struct Body: Encodable {
      let messageId: String
      let answer: ChatGmailAnswer?
    }
    struct Updated: Decodable {
      let mailDraftId: String
      let mailDraft: ChatMailDraft
    }
    guard draft.provider == "gmail", let messageID = draft.gmailMessageId, !messageID.isEmpty
    else { throw APIClientError.incompatibleData }
    let body = try JSONEncoder().encode(Body(messageId: messageID, answer: answer))
    let result: APIResponse
    switch action {
    case .read:
      result = try await data("/api/mail/drafts/\(id)/read-reviewed", method: "POST", body: body)
    case .send:
      result = try await data("/api/mail/drafts/\(id)/send-reviewed", method: "POST", body: body)
    case .trash:
      result = try await data("/api/mail/drafts/\(id)/trash-reviewed", method: "POST", body: body)
    }
    switch result.response.statusCode {
    case 200:
      let envelope = try Self.decoder().decode(Updated.self, from: result.data)
      guard envelope.mailDraftId.lowercased() == id.lowercased(),
        envelope.mailDraft.provider == "gmail"
      else {
        throw APIClientError.incompatibleData
      }
      let updated = envelope.mailDraft
      if action == .read, updated.gmailReview != .ready || !updated.detailAvailable {
        throw APIClientError.incompatibleData
      }
      if action == .trash, updated.status != .deleted || updated.gmailReview != .trashed {
        throw APIClientError.incompatibleData
      }
      return .updated(
        action == .send && updated.gmailReview == nil
          ? updated.withStatus(updated.status, parts: draft) : updated)
    case 202:
      return .approval(try Self.decoder().decode(ChatGmailApproval.self, from: result.data))
    case 204:
      return .declined
    default:
      throw APIClientError.invalidResponse
    }
  }

  public func sendMailDrafts(ids: [String]) async throws -> [ChatMailDraftBatchSendItem] {
    struct Body: Encodable { let mailDraftIds: [String] }
    struct Envelope: Decodable { let results: [ChatMailDraftBatchSendItem] }
    let encoded = try JSONEncoder().encode(Body(mailDraftIds: ids))
    let envelope: Envelope = try await request(
      "/api/mail/drafts/send", method: "POST", body: encoded)
    return envelope.results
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

  /// Streams verified member headers for a stored batch via NDJSON.
  public func reviewMailDraftBatch(
    id: String, onItem: @Sendable (ChatMailReviewItem) async throws -> Void
  ) async throws {
    try await streamNDJSON(
      "/api/mail/batches/\(id)/review", as: ChatMailReviewItem.self, onItem: onItem)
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

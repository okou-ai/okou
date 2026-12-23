import Foundation

public enum ChatGmailAttachmentAccess: Equatable, Sendable, Decodable {
  case ready
  case submitted
  case connect(email: String, reconnectID: String?)

  public init(from decoder: Decoder) throws {
    struct Account: Decodable {
      let intent: String
      let connectionId: String?
    }
    struct Access: Decodable {
      let kind: String
      let email: String?
      let account: Account?
    }
    let value = try Access(from: decoder)
    switch value.kind {
    case "ready": self = .ready
    case "submitted": self = .submitted
    case "connect":
      guard let email = value.email, !email.isEmpty, let account = value.account else {
        throw APIClientError.incompatibleData
      }
      switch (account.intent, account.connectionId) {
      case ("add", nil): self = .connect(email: email, reconnectID: nil)
      case ("reconnect", let id?) where ChatGmailAttachmentRequest.validID(id):
        self = .connect(email: email, reconnectID: id)
      default: throw APIClientError.incompatibleData
      }
    default: throw APIClientError.incompatibleData
    }
  }
}

extension APIClient {
  public func gmailAttachmentAccess(_ card: ChatGmailAttachmentRequest) async throws
    -> ChatGmailAttachmentAccess
  {
    try await request(
      "/api/web/chats/\(card.threadID)/gmail-attachments/\(card.eventID)",
      headers: ["Cache-Control": "no-store"])
  }

  /// The POST creates the input itself. Never send a second prompt through the composer.
  public func approveGmailAttachments(
    _ card: ChatGmailAttachmentRequest, authorizedConnectionID: String? = nil
  ) async throws -> ChatGmailAttachmentAccess {
    struct Approval: Encodable {
      let decision = "allow_once"
      let sourceUrl: String
      let authorizedConnectionId: String?
    }
    struct Receipt: Decodable { let threadId: String }
    if let authorizedConnectionID, !ChatGmailAttachmentRequest.validID(authorizedConnectionID) {
      throw APIClientError.invalidResponse
    }
    let body = Approval(sourceUrl: card.sourceURL, authorizedConnectionId: authorizedConnectionID)
    let result = try await data(
      "/api/web/chats/\(card.threadID)/gmail-attachments/\(card.eventID)",
      method: "POST", body: JSONEncoder().encode(body))
    switch result.response.statusCode {
    case 201:
      let receipt = try Self.decoder().decode(Receipt.self, from: result.data)
      guard receipt.threadId.lowercased() == card.threadID.lowercased() else {
        throw APIClientError.invalidResponse
      }
      return .submitted
    case 200 where authorizedConnectionID == nil:
      let access = try Self.decoder().decode(ChatGmailAttachmentAccess.self, from: result.data)
      guard case .connect = access else { throw APIClientError.incompatibleData }
      return access
    default: throw APIClientError.incompatibleData
    }
  }
}

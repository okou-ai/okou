import Foundation

public enum ChatGmailAttachmentAccess: Equatable, Sendable, Decodable {
  case ready
  case submitted

  public init(from decoder: Decoder) throws {
    struct Access: Decodable { let kind: String }
    switch try Access(from: decoder).kind {
    case "ready": self = .ready
    case "submitted": self = .submitted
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
  public func approveGmailAttachments(_ card: ChatGmailAttachmentRequest) async throws {
    struct Approval: Encodable {
      let decision = "allow_once"
      let sourceUrl: String
    }
    struct Receipt: Decodable { let threadId: String }
    let body = Approval(sourceUrl: card.sourceURL)
    let result = try await data(
      "/api/web/chats/\(card.threadID)/gmail-attachments/\(card.eventID)",
      method: "POST", body: JSONEncoder().encode(body))
    guard result.response.statusCode == 201 else { throw APIClientError.incompatibleData }
    let receipt = try Self.decoder().decode(Receipt.self, from: result.data)
    guard receipt.threadId.lowercased() == card.threadID.lowercased() else {
      throw APIClientError.invalidResponse
    }
  }
}

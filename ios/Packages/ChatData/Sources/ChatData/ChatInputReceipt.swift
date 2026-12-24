import Foundation

extension APIClient {
  public func hasSubmittedResponse(_ form: ChatElicitation) async throws -> Bool {
    try await hasSubmittedInput(threadID: form.threadID, requestID: form.requestID)
  }

  func hasSubmittedInput(threadID: String, requestID: String) async throws -> Bool {
    try await inputStatus(threadID: threadID, requestID: requestID) != "unavailable"
  }

  func inputStatus(threadID: String, requestID: String) async throws -> String {
    struct Receipt: Decodable {
      let threadId: String
      let eventId: String
      let status: String
    }
    let receipt: Receipt = try await request(
      "/api/chat-threads/\(threadID)/inputs/\(requestID)/status")
    guard receipt.threadId.lowercased() == threadID.lowercased(),
      receipt.eventId.lowercased() == requestID
    else { throw APIClientError.invalidResponse }
    return receipt.status
  }
}

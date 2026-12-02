import ChatDomain
import Foundation

/// The server's suggestion for a thread's latest completed user input, requested on demand.
/// It is never part of the durable transcript.
struct ChatThreadFollowup: Decodable, Sendable {
  enum Status: String, Decodable, Sendable {
    case available, ineligible, unavailable
  }

  let userEventId: String
  let followup: ChatRecommendedFollowup?
  let status: Status
}

extension APIClient {
  /// The follow-up for `userEventID`, or nil when the server offers none for that same input.
  /// A chat that is gone or no longer readable has no follow-up rather than an error.
  public func recommendedFollowup(threadID: String, userEventID: String) async throws
    -> ChatRecommendedFollowup?
  {
    struct Demand: Encodable { let userEventId: String }
    let response: ChatThreadFollowup
    do {
      response = try await request(
        "/api/chat-threads/\(threadID)/followup", method: "POST",
        body: JSONEncoder().encode(Demand(userEventId: userEventID)), as: ChatThreadFollowup.self)
    } catch let error as APIClientError where [401, 403, 404].contains(error.statusCode ?? 0) {
      return nil
    }
    guard response.status == .available, response.userEventId == userEventID else { return nil }
    return response.followup
  }
}

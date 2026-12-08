import Foundation

/// Match the HTTP history cursor against the row it names before a fixture observes the request.
public func requireChatEventRowsRequest(
  _ request: URLRequest, threadID: String, eventIDAt: (Int) throws -> String?
) throws -> (after: Int, limit: Int) {
  guard let url = request.url,
    let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems,
    let sequence = items.first(where: { $0.name == "sinceSeqId" })?.value,
    let after = Int(sequence), after >= 0
  else { throw URLError(.unsupportedURL) }
  var expected = ["sinceSeqId": sequence]
  var limit = 50
  if let item = items.first(where: { $0.name == "limit" }) {
    guard let raw = item.value, let size = Int(raw), (1...50).contains(size)
    else { throw URLError(.unsupportedURL) }
    expected["limit"] = raw
    limit = size
  }
  if after > 0 {
    guard let raw = items.first(where: { $0.name == "sinceEventId" })?.value,
      let id = UUID(uuidString: raw), let stored = try eventIDAt(after),
      UUID(uuidString: stored) == id
    else { throw URLError(.unsupportedURL) }
    expected["sinceEventId"] = raw
  }
  guard
    matchesChatRequest(
      request, method: "GET", path: "/api/chat-threads/\(threadID)/event-rows", query: expected)
  else { throw URLError(.unsupportedURL) }
  return (after, limit)
}

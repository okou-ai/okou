import Foundation

/// Enforce the page contract for handwritten history responders as well as the shared builder.
func validateFixtureHistoryResponse(_ response: ChatHTTPResponse, to request: URLRequest) throws {
  guard (200..<300).contains(response.status), let url = request.url,
    url.path.hasSuffix("/event-rows")
  else { return }
  let path = url.path.split(separator: "/")
  guard path.count == 4, path[0] == "api", path[1] == "chat-threads" else { return }
  let thread = String(path[2])
  let starting = try ChatEventRowsCursor(request, threadID: thread)
  struct Page: Decodable {
    struct Row: Decodable {
      let id: UUID
      let seqId: Int
      let chatThreadId: String
    }
    struct Cursor: Decodable {
      let lastSeqId: Int
      let lastEventId: UUID?
      enum CodingKeys: String, CodingKey { case lastSeqId, lastEventId }
      init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        lastSeqId = try values.decode(Int.self, forKey: .lastSeqId)
        lastEventId = try values.decode(UUID?.self, forKey: .lastEventId)
      }
    }
    let rows: [Row]
    let cursor: Cursor
    let hasMore: Bool
  }
  guard let page = try? JSONDecoder().decode(Page.self, from: Data(response.body.utf8)),
    page.rows.count <= starting.limit, !page.hasMore || !page.rows.isEmpty
  else { throw URLError(.badServerResponse) }
  var lastSequence = starting.after
  var lastID = starting.eventID
  for row in page.rows {
    guard row.chatThreadId == thread, row.seqId > lastSequence else {
      throw URLError(.badServerResponse)
    }
    lastSequence = row.seqId
    lastID = row.id
  }
  guard page.cursor.lastSeqId == lastSequence, page.cursor.lastEventId == lastID else {
    throw URLError(.badServerResponse)
  }
}

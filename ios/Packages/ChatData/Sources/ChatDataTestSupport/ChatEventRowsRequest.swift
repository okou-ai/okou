import Foundation

/// The list endpoints use a sequence alone. Thread history uses a sequence and its row ID.
public func listEventsCursor(_ request: URLRequest, path: String) throws -> Int {
  guard let url = request.url, let parts = URLComponents(url: url, resolvingAgainstBaseURL: false)
  else { throw URLError(.unsupportedURL) }
  if (parts.queryItems ?? []).isEmpty {
    guard matchesChatRequest(request, method: "GET", path: path)
    else { throw URLError(.unsupportedURL) }
    return 0
  }
  let minimum = path == "/api/projects/events" ? 0 : 1
  guard let raw = parts.queryItems?.first?.value, let sequence = Int(raw), sequence >= minimum,
    matchesChatRequest(request, method: "GET", path: path, query: ["sinceSeqId": raw])
  else { throw URLError(.unsupportedURL) }
  return sequence
}

/// Return list changes strictly beyond the requested sequence, even when the log is sparse.
public func listEventsResponse(
  _ request: URLRequest, path: String, events: [String], pageSize: Int = .max
) throws -> ChatHTTPResponse {
  struct Event: Decodable { let seqId: Int }
  let after = try listEventsCursor(request, path: path)
  let remaining = try events.filter { event in
    try JSONDecoder().decode(Event.self, from: Data(event.utf8)).seqId > after
  }
  let page = remaining.prefix(pageSize)
  return ChatHTTPResponse(
    body:
      #"{"events":[\#(page.joined(separator: ","))],"hasMore":\#(page.count < remaining.count)}"#)
}

struct ChatEventRowsCursor {
  let after: Int
  let limit: Int
  let eventID: UUID?

  init(_ request: URLRequest, threadID: String) throws {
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
        isAPIUUID(raw), let id = UUID(uuidString: raw)
      else { throw URLError(.unsupportedURL) }
      eventID = id
      expected["sinceEventId"] = raw
    } else {
      eventID = nil
    }
    guard
      matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(threadID)/event-rows", query: expected)
    else { throw URLError(.unsupportedURL) }
    self.after = after
    self.limit = limit
  }
}

/// Read only the row identity when matching a stored event or an idempotent retry.
func fixtureEventID(in row: String) throws -> String {
  struct Identity: Decodable { let id: String }
  return try JSONDecoder().decode(Identity.self, from: Data(row.utf8)).id
}

/// Match the cursor against the seeded row before a fixture observes the request.
public func requireChatEventRowsRequest(
  _ request: URLRequest, threadID: String, eventIDAt: (Int) throws -> String?
) throws -> (after: Int, limit: Int) {
  let cursor = try ChatEventRowsCursor(request, threadID: threadID)
  if let id = cursor.eventID {
    guard let stored = try eventIDAt(cursor.after), UUID(uuidString: stored) == id
    else { throw URLError(.unsupportedURL) }
  }
  return (cursor.after, cursor.limit)
}

/// Serve a bounded page from the scenario's actual rows, including sparse sequence numbers.
/// A snapshot-backed fixture can supply its anchor when it owns only the tail.
public func chatEventRowsResponse(
  _ request: URLRequest, threadID: String, rows: [String],
  snapshot: (sequence: Int, eventID: String)? = nil
) throws -> ChatHTTPResponse {
  struct Identity: Decodable {
    let id: String
    let seqId: Int
    let chatThreadId: String
  }
  let identities = try rows.map { try JSONDecoder().decode(Identity.self, from: Data($0.utf8)) }
  let (after, limit) = try requireChatEventRowsRequest(request, threadID: threadID) { sequence in
    if let snapshot, snapshot.sequence == sequence { return snapshot.eventID }
    return identities.first { $0.seqId == sequence && $0.chatThreadId == threadID }?.id
  }
  guard after >= (snapshot?.sequence ?? 0),
    identities.allSatisfy({ $0.chatThreadId == threadID })
  else { throw URLError(.unsupportedURL) }
  let start = identities.firstIndex { $0.seqId > after } ?? rows.count
  let page = rows[start...].prefix(limit)
  let last = page.indices.last.map { identities[$0] }
  let lastID = last?.id ?? identities.first { $0.seqId == after }?.id ?? snapshot?.eventID
  let encodedID = try JSONEncoder().encodeString(lastID)
  return ChatHTTPResponse(
    body: """
      {"rows":[\(page.joined(separator: ","))],"cursor":{"lastEventId":\(encodedID),"lastSeqId":\(last?.seqId ?? after)},"hasMore":\(page.endIndex < rows.count)}
      """)
}

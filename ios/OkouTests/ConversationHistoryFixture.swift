import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization

@testable import Okou

/// Mixed variable-height messages served through the real event-decoding and replay boundary.
final class ConversationHistoryFixture: Sendable {
  struct UsageResponse: Sendable {
    let runIDs: Set<String>
    let respond: @Sendable ([String]) async throws -> ChatHTTPResponse
  }

  static let threadID = "60000000-0000-4000-8000-000000000001"
  let http: ChatHTTPFixture
  let requests = HistoryRequests()
  private let rows: HistoryRows

  convenience init(
    count: Int = 100, beforeRequest: (@Sendable () throws -> Void)? = nil,
    snapshot: ChatHTTPFixture.Handler? = nil,
    threadSnapshot: ChatHTTPFixture.Handler? = nil,
    beforeEventRows: (@Sendable (URLRequest) async throws -> Void)? = nil,
    eventRowsStatus: @escaping @Sendable () -> Int = { 200 },
    additional: ChatHTTPFixture.Handler? = nil,
    indicators: ChatHTTPFixture.Handler? = nil
  ) {
    self.init(
      rows: (0..<count).map { Self.row($0 + 1) }, beforeRequest: beforeRequest, snapshot: snapshot,
      threadSnapshot: threadSnapshot,
      beforeEventRows: beforeEventRows, eventRowsStatus: eventRowsStatus,
      additional: additional, indicators: indicators)
  }

  init(
    rows initial: [String], beforeRequest: (@Sendable () throws -> Void)? = nil,
    file: (id: String, url: URL)? = nil,
    usage: UsageResponse? = nil, artifactResources: ChatHTTPFixture.Handler? = nil,
    snapshot: ChatHTTPFixture.Handler? = nil, send: ChatHTTPFixture.Handler? = nil,
    threadSnapshot: ChatHTTPFixture.Handler? = nil,
    beforeEventRows: (@Sendable (URLRequest) async throws -> Void)? = nil,
    eventRowsStatus: @escaping @Sendable () -> Int = { 200 },
    followup: ChatHTTPFixture.Handler? = nil,
    additional: ChatHTTPFixture.Handler? = nil,
    indicators: ChatHTTPFixture.Handler? = nil
  ) {
    let rows = HistoryRows(initial)
    self.rows = rows
    let requests = requests
    let path = "/api/chat-threads/\(Self.threadID)"
    let methods = Self.expectedMethods(for: path)
    http = ChatHTTPFixture.api(
      onHandledRequest: { request in
        requests.values.withLock {
          $0.append("\(request.httpMethod ?? "GET") \(request.url!.path)")
        }
        if request.url?.path == "/api/chat/events" {
          requests.sentMessages.withLock { $0.append(chatRequestBody(request)) }
        }
      },
      handler: { request in
        let requestPath = request.url?.path ?? ""
        if let method = methods[requestPath], request.httpMethod != method {
          throw URLError(.unsupportedURL)
        }
        let artifactPath =
          requestPath.hasPrefix("/api/artifact-references/")
          || requestPath == "/api/artifacts/by-url"
        let artifactRequest = artifactResources != nil && artifactPath
        if artifactRequest, request.httpMethod != "GET" { throw URLError(.unsupportedURL) }
        let page =
          requestPath.hasSuffix("/event-rows")
          ? try requireChatEventRowsRequest(request, threadID: Self.threadID) { sequence in
            try rows.values.withLock { try Self.rowID(at: sequence, in: $0) }
          } : nil
        let fileResponse =
          requestPath == "/api/web/file-url"
          ? try file.map { try fixtureFileURLResponse(request, id: $0.id, url: $0.url) } : nil
        let usageIDs =
          requestPath == path + "/usage"
          ? try runUsageRequestIDs(request, threadID: Self.threadID, allowedIDs: usage?.runIDs)
          : nil
        try beforeRequest?()
        if let usageIDs {
          if let usage { return try await usage.respond(usageIDs) }
          return ChatHTTPResponse(body: #"{"runs":[]}"#)
        }
        if let page {
          try await beforeEventRows?(request)
          return try Self.eventRowsResponse(rows: rows, page: page, status: eventRowsStatus())
        }
        if let artifactResources, artifactRequest {
          return try await artifactResources(request)
        }
        if let response = try await Self.navigationResponse(
          request, path: path, threadSnapshot: threadSnapshot,
          indicators: indicators, additional: additional)
        {
          return response
        }
        switch request.url?.path {
        case "/api/web/file-url":
          if let fileResponse { return fileResponse }
          return try await Self.fallbackResponse(
            request, path: path, followup: followup, additional: additional)
        case path + "/event-snapshot":
          if let snapshot { return try await snapshot(request) }
          return ChatHTTPResponse(
            status: 404,
            body:
              "{\"error\":{\"code\":\"CHAT_EVENT_SNAPSHOT_NOT_FOUND\",\"message\":\"No snapshot\"}}"
          )
        case path:
          return ChatHTTPResponse(body: "{\"lastReadAt\":null}")
        case path + "/mark-read":
          return ChatHTTPResponse(body: "{\"lastReadAt\":\"2026-10-20T00:00:00Z\"}")
        case "/api/chat/events":
          if let send { return try await send(request) }
          try requireChatEventTarget(request, threadID: Self.threadID)
          return ChatHTTPResponse(
            status: 503, body: "{\"error\":{\"message\":\"Delivery unavailable\"}}")
        default:
          return try await Self.fallbackResponse(
            request, path: path, followup: followup, additional: additional)
        }
      })
  }

  /// A completed turn's follow-up has no suggestion unless the test supplies one.
  private static func fallbackResponse(
    _ request: URLRequest, path: String, followup: ChatHTTPFixture.Handler?,
    additional: ChatHTTPFixture.Handler?
  ) async throws -> ChatHTTPResponse {
    if request.url?.path == path + "/followup" {
      if let followup { return try await followup(request) }
      return try unavailableFollowupResponse(request, threadID: Self.threadID)
    }
    if let additional { return try await additional(request) }
    throw URLError(.unsupportedURL)
  }

  private static func navigationResponse(
    _ request: URLRequest, path: String, threadSnapshot: ChatHTTPFixture.Handler?,
    indicators: ChatHTTPFixture.Handler?, additional: ChatHTTPFixture.Handler?
  ) async throws -> ChatHTTPResponse? {
    switch request.url?.path {
    case "/api/indicators":
      if let indicators { return try await indicators(request) }
      if let additional { return try await additional(request) }
      return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
    case "/api/chat-threads/snapshot":
      if let threadSnapshot { return try await threadSnapshot(request) }
      return Self.threadSnapshotResponse()
    case "/api/chat-threads/events":
      let since = try listEventsCursor(request, path: "/api/chat-threads/events")
      let event = """
        {"id":"60000000-0000-4000-8000-000000000090","seqId":1,"kind":"created","chatThreadId":"\(Self.threadID)","title":"History","createdAt":"2026-10-20T00:00:00Z"}
        """
      return ChatHTTPResponse(body: "{\"events\":[\(since == 0 ? event : "")],\"hasMore\":false}")
    case "/api/ios-notifications/prefetch":
      return ChatHTTPResponse(body: #"{"success":true}"#)
    case path + "/activity-summary":
      let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      let data = try JSONSerialization.data(withJSONObject: [
        "runId": body["runId"] ?? "", "status": "ineligible", "messages": []
      ])
      return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
    case "/api/connector-catalog/slack":
      return ChatHTTPResponse(body: ConnectorHTTPFixtures.catalog())
    case "/api/connector-accounts/connections":
      return ChatHTTPResponse(
        body: #"{"connections":[],"nextCursor":null,"defaultConnection":null}"#)
    case path + "/connector-selections": return ChatHTTPResponse(body: "{\"selections\":[]}")
    case path + "/metadata":
      return ChatHTTPResponse(
        body:
          "{\"id\":\"\(Self.threadID)\",\"computerUseHostId\":null,\"cloudBrowserEnabled\":false}"
      )
    default: return nil
    }
  }

  private static func expectedMethods(for path: String) -> [String: String] {
    [
      "/api/indicators": "GET",
      "/api/chat-threads/snapshot": "GET",
      "/api/chat-threads/events": "GET",
      "/api/ios-notifications/prefetch": "POST",
      path + "/activity-summary": "POST",
      path + "/followup": "POST",
      "/api/connector-catalog/slack": "GET",
      "/api/connector-accounts/connections": "GET",
      path + "/usage": "POST",
      "/api/web/file-url": "GET",
      path + "/event-snapshot": "GET",
      path + "/event-rows": "GET",
      path: "GET",
      path + "/mark-read": "POST",
      path + "/connector-selections": "GET",
      path + "/metadata": "GET",
      "/api/chat/events": "POST"
    ]
  }

  private static func eventRowsResponse(
    rows: HistoryRows, page: (after: Int, limit: Int), status: Int
  ) throws -> ChatHTTPResponse {
    if status != 200 {
      return ChatHTTPResponse(
        status: status, body: #"{"error":{"message":"History unavailable"}}"#)
    }
    return try rows.values.withLock { values in
      let last = min(values.count, page.after + page.limit)
      let identity = try rowID(at: last, in: values)
      let cursorID = identity.map { "\"\($0)\"" } ?? "null"
      return ChatHTTPResponse(
        body: """
          {"rows":[\(values[page.after..<last].joined(separator: ","))],"cursor":{"lastEventId":\(cursorID),"lastSeqId":\(last)},"hasMore":\(last < values.count)}
          """)
    }
  }

  private static func rowID(at sequence: Int, in values: [String]) throws -> String? {
    guard sequence > 0, sequence <= values.count else { return nil }
    return try JSONDecoder().decode(EventIdentity.self, from: Data(values[sequence - 1].utf8)).id
  }

  static func threadSnapshotResponse() -> ChatHTTPResponse {
    ChatHTTPResponse(
      body: """
        {"chatThreads":[{"id":"\(threadID)","title":"History","createdAt":"2026-10-20T00:00:00Z","updatedAt":"2026-10-20T00:00:00Z","sortAt":"2026-10-20T00:00:00Z"}],"latestEventId":null,"latestSeqId":null}
        """)
  }

  func appendMessage() { rows.values.withLock { $0.append(Self.row($0.count + 1)) } }

  func append(_ row: String) { rows.values.withLock { $0.append(row) } }

  func revoke(_ sequence: Int) {
    rows.values.withLock { values in
      values.append(Self.row(values.count + 1, revokes: sequence))
    }
  }

  @MainActor
  func conversation(
    cache: ChatCache? = nil, sharedSync: ChatSync? = nil,
    isVisible: @escaping @MainActor () -> Bool = { true }
  ) -> ConversationStore {
    let sync = sharedSync ?? ChatSync(client: http.client, cache: cache)
    return ConversationStore(
      thread: ChatThread(
        id: Self.threadID, title: "History", createdAt: .now,
        updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      sync: sync, commands: ChatCommands(client: http.client, sync: sync),
      graph: makeTestWorkspaceGraph(),
      webURL: http.baseURL, messageMarkdown: MessageMarkdownCache(baseURL: http.baseURL),
      isVisible: isVisible, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {})
  }

  static func id(_ sequence: Int) -> String {
    String(format: "60000000-0000-4000-8000-%012d", sequence + 10)
  }

  private static func row(_ sequence: Int, revokes: Int? = nil) -> String {
    let text =
      sequence.isMultiple(of: 5)
      ? "## Message \(sequence)\n\n```swift\nlet example = \(sequence)\n```\n\n| A | B |\n|---|---|\n| 1 | 2 |"
      : "Message \(sequence)\n\n"
        + String(repeating: "Variable height content. ", count: sequence % 4 + 1)
    let payload: Data
    let type: String
    if revokes != nil {
      type = "control.revoke"
      payload = Data("null".utf8)
    } else if sequence.isMultiple(of: 2) {
      type = "output.message"
      payload = try! JSONEncoder().encode(["content": text])
    } else {
      type = "input.prompt"
      payload = try! JSONEncoder().encode(
        UserPayload(userMessage: Document(parts: [Part(text: text)])))
    }
    return """
      {"id":"\(id(sequence))","chatThreadId":"\(threadID)","runId":null,"revokesEventId":\(revokes.map { "\"\(id($0))\"" } ?? "null"),"contextType":null,"contextId":null,"runEventSequenceNumber":null,"runEventId":null,"seqId":\(sequence),"createdAt":"2026-10-08T00:00:00.000Z","eventType":"\(type)","payload":\(String(data: payload, encoding: .utf8)!)}
      """
  }

  private struct EventIdentity: Decodable { let id: String }
  private struct UserPayload: Encodable { let userMessage: Document }
  private struct Document: Encodable {
    let version = 1
    let parts: [Part]
  }
  private struct Part: Encodable {
    let type = "text"
    let text: String
  }
}

private final class HistoryRows: Sendable {
  let values: Mutex<[String]>
  init(_ rows: [String]) { values = Mutex(rows) }
}

final class HistoryRequests: Sendable {
  let values = Mutex<[String]>([])
  let sentMessages = Mutex<[Data]>([])
}

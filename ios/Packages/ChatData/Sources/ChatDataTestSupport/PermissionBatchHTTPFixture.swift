import Foundation
import Synchronization

/// Isolated grants and chat event HTTP boundaries for batch permission consumers.
public final class PermissionBatchHTTPFixture: Sendable {
  public static let threadID = PermissionHTTPFixture.threadID
  public static let items = [
    ["connectorSlug": "gmail", "permission": "mail.read"],
    ["connectorSlug": "gmail", "permission": "mail.send"],
    ["connectorSlug": "google-drive", "permission": "files.read"],
    ["connectorSlug": "google-drive", "permission": "files.write"]
  ]

  public struct Grant: Codable, Sendable {
    public var connectorSlug: String
    public var permission: String
    public var action: String
    public var expiresAt: String?
    public init(
      connectorSlug: String = "gmail", permission: String = "mail.read",
      action: String = "allow", expiresAt: String? = nil
    ) {
      self.connectorSlug = connectorSlug
      self.permission = permission
      self.action = action
      self.expiresAt = expiresAt
    }
  }

  public struct State: Sendable {
    public var metadataThreadID = PermissionBatchHTTPFixture.threadID
    public var grants: [Grant] = []
    public var grantExpiry = "2099-01-01T00:00:00Z"
    public var metadataStatus: [String: Int] = [:]
    public var grantReadStatus = 200
    public var failConnector: String?
    public var loseResponseForConnector: String?
    public var loseResumeResponseOnce = false
    public var failReadbackAfterWrite = false
    public var requests: [URLRequest] = []
    public var events: [String] = []
    public init() {}

    fileprivate func historyID(at sequence: Int) throws -> String? {
      if sequence == 1 { return PermissionHTTPFixture.messageID }
      guard sequence >= 2, sequence - 2 < events.count else { return nil }
      struct Identity: Decodable { let id: String }
      return try JSONDecoder().decode(Identity.self, from: Data(events[sequence - 2].utf8)).id
    }
  }

  public final class ServerState: Sendable {
    private let storage: Mutex<State>
    init(_ initial: State) { storage = Mutex(initial) }
    public func withLock<T>(_ operation: (inout State) throws -> T) rethrows -> T {
      try storage.withLock { try operation(&$0) }
    }
  }

  public let state: ServerState
  public let http: ChatHTTPFixture
  public let link: String

  public static func actionURL(
    items: [[String: String]] = PermissionBatchHTTPFixture.items, callback: Bool = true,
    duration: String? = nil
  ) -> String {
    var components = URLComponents()
    components.path = "/connectors/permissions/batch"
    let json = try! JSONSerialization.data(withJSONObject: items, options: [.sortedKeys])
    components.queryItems = [
      URLQueryItem(name: "orgId", value: ChatHTTPFixture.workspaceID),
      URLQueryItem(name: "userId", value: ChatHTTPFixture.userID),
      URLQueryItem(name: "items", value: String(data: json, encoding: .utf8)!),
      URLQueryItem(name: "action", value: "allow")
    ]
    if let duration {
      components.queryItems!.append(URLQueryItem(name: "expiresIn", value: duration))
    }
    if callback {
      components.queryItems! += [
        URLQueryItem(name: "threadId", value: threadID),
        URLQueryItem(name: "callbackPrompt", value: "Continue after permissions")
      ]
    }
    return components.string!
  }

  public init(
    items: [[String: String]] = PermissionBatchHTTPFixture.items,
    initial: State = State(), onUnhandledRequest: @escaping @Sendable (String) -> Void,
    beforeRequest: @escaping @Sendable (URLRequest) async -> Void = { _ in }
  ) {
    let link = Self.actionURL(items: items)
    self.link = link
    state = ServerState(initial)
    let state = state
    http = ChatHTTPFixture(onUnhandledRequest: onUnhandledRequest) { request in
      let path = request.url?.path ?? ""
      let threadPath = "/api/chat-threads/\(Self.threadID)"
      let page =
        path.hasSuffix("/event-rows")
        ? try requireChatEventRowsRequest(request, threadID: Self.threadID) { sequence in
          try state.withLock { try $0.historyID(at: sequence) }
        } : nil
      await beforeRequest(request)
      try Task.checkCancellation()
      var request = request
      request.httpBody = chatRequestBody(request)
      return try state.withLock { value in
        value.requests.append(request)
        if request.httpMethod == "GET", path == threadPath + "/metadata" {
          return Self.response([
            "id": value.metadataThreadID,
            "computerUseHostId": NSNull(), "cloudBrowserEnabled": false
          ])
        }
        for (slug, label) in ["gmail": "Gmail", "google-drive": "Google Drive", "neon": "Neon"]
        where request.httpMethod == "GET" && path == "/api/connector-catalog/\(slug)/permissions" {
          if let status = value.metadataStatus[slug], status != 200 {
            return Self.error(status)
          }
          return Self.response([
            "permissions": [
              "connectorSlug": slug, "label": label,
              "permissions": items.filter { $0["connectorSlug"] == slug }.map {
                ["name": $0["permission"]!, "description": "Use \($0["permission"]!)"]
              },
              "defaultPolicy": ["permissionDefault": "ask", "unknownPolicy": "ask"]
            ]
          ])
        }
        if path == "/api/connector-permissions" {
          return try Self.connectorPermissions(request, state: &value)
        }
        if request.httpMethod == "GET", path == threadPath + "/event-snapshot" {
          return ChatHTTPResponse(
            status: 404,
            body: """
              {"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}
              """)
        }
        if let page {
          let initial = Self.row(
            id: PermissionHTTPFixture.messageID, sequence: 1, type: "output.message",
            payload: ["content": link])
          let rows = [initial] + value.events
          let last = min(rows.count, page.after + page.limit)
          guard page.after <= last, let latest = try value.historyID(at: last)
          else { throw URLError(.unsupportedURL) }
          return ChatHTTPResponse(
            body: """
              {"rows":[\(rows[page.after..<last].joined(separator: ","))],"cursor":{"lastEventId":"\(latest)","lastSeqId":\(last)},"hasMore":\(last < rows.count)}
              """)
        }
        if request.httpMethod == "GET", path == threadPath {
          return Self.response(["lastReadAt": NSNull()])
        }
        if request.httpMethod == "POST", path == "/api/chat/events" {
          let body = try JSONSerialization.jsonObject(with: request.httpBody!) as! [String: Any]
          let eventID = body["clientEventId"] as! String
          if !value.events.contains(where: { $0.contains(eventID) }) {
            value.events.append(
              Self.row(
                id: eventID, sequence: value.events.count + 2, type: "input.prompt",
                payload: ["userMessage": body["userMessage"]!]))
          }
          if value.loseResumeResponseOnce {
            value.loseResumeResponseOnce = false
            return Self.error(503)
          }
          return Self.response(["threadId": Self.threadID])
        }
        throw URLError(.unsupportedURL)
      }
    }
  }

  private static func connectorPermissions(_ request: URLRequest, state value: inout State) throws
    -> ChatHTTPResponse
  {
    let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems
    if request.httpMethod == "GET" {
      if value.grantReadStatus != 200 { return Self.error(value.grantReadStatus) }
      let slug = query?.first { $0.name == "connectorSlug" }?.value ?? ""
      return Self.memberGrants(slug, grants: value.grants)
    }
    guard request.httpMethod == "PUT" else { throw URLError(.unsupportedURL) }
    struct Body: Decodable {
      struct Target: Decodable { let connectorSlug: String }
      let target: Target
      let mode: String
      let grants: [Edit]
    }
    let body = try JSONDecoder().decode(Body.self, from: request.httpBody!)
    if value.failConnector == body.target.connectorSlug { return Self.error(503) }
    Self.apply(body.grants, slug: body.target.connectorSlug, state: &value)
    if value.failReadbackAfterWrite { value.grantReadStatus = 503 }
    if value.loseResponseForConnector == body.target.connectorSlug {
      value.loseResponseForConnector = nil
      return Self.error(503)
    }
    return Self.memberGrants(body.target.connectorSlug, grants: value.grants)
  }

  private struct Edit: Decodable {
    let permission: String
    let expiresIn: String
  }

  private static func apply(_ edits: [Edit], slug: String, state: inout State) {
    for edit in edits {
      state.grants.removeAll { $0.connectorSlug == slug && $0.permission == edit.permission }
      state.grants.append(
        Grant(
          connectorSlug: slug, permission: edit.permission,
          expiresAt: edit.expiresIn == "always" ? nil : state.grantExpiry))
    }
  }

  private static func memberGrants(_ slug: String, grants: [Grant]) -> ChatHTTPResponse {
    Self.response([
      "target": ["kind": "builtin", "connectorSlug": slug],
      "grants": grants.filter { $0.connectorSlug == slug }.map { grant in
        [
          "permission": grant.permission, "action": grant.action,
          "expiresAt": grant.expiresAt as Any? ?? NSNull()
        ]
      }
    ])
  }

  private static func error(_ status: Int) -> ChatHTTPResponse {
    ChatHTTPResponse(
      status: status, body: "{\"error\":{\"message\":\"Permission request failed\"}}")
  }

  private static func response(_ value: [String: Any]) -> ChatHTTPResponse {
    ChatHTTPResponse(
      body: try! JSONSerialization.string(withJSONObject: value))
  }

  private static func row(
    id: String, sequence: Int, type: String, payload: [String: Any]
  ) -> String {
    let encoded = try! JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys])
    return """
      {"id":"\(id)","chatThreadId":"\(threadID)","runId":"61000000-0000-4000-8000-000000000004","seqId":\(sequence),"createdAt":"2026-11-03T00:00:00Z","eventType":"\(type)","payload":\(String(data: encoded, encoding: .utf8)!)}
      """
  }
}

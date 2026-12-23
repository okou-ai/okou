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
      return try fixtureEventID(in: events[sequence - 2])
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
      var request = request
      request.httpBody = chatRequestBody(request)
      let permission =
        path == "/api/connector-permissions" ? try PermissionOperation(request, items: items) : nil
      let continuation =
        path == "/api/chat/events"
        ? try permissionContinuation(request, threadID: Self.threadID) : nil
      let page =
        path == threadPath + "/event-rows"
        ? try requireChatEventRowsRequest(request, threadID: Self.threadID) { sequence in
          try state.withLock { try $0.historyID(at: sequence) }
        } : nil
      let catalog = ["gmail": "Gmail", "google-drive": "Google Drive", "neon": "Neon"]
      let metadata = catalog.first { slug, _ in
        items.contains { $0["connectorSlug"] == slug }
          && matchesChatRequest(
            request, method: "GET", path: "/api/connector-catalog/\(slug)/permissions")
      }
      guard
        permission != nil || continuation != nil || page != nil || metadata != nil
          || [threadPath, threadPath + "/metadata", threadPath + "/event-snapshot"].contains(
            where: {
              matchesChatRequest(request, method: "GET", path: $0)
            })
      else { throw URLError(.unsupportedURL) }
      await beforeRequest(request)
      try Task.checkCancellation()
      return try state.withLock { value in
        value.requests.append(request)
        if request.httpMethod == "GET", path == threadPath + "/metadata" {
          return ChatHTTPResponse.threadMetadata(id: value.metadataThreadID)
        }
        if let (slug, label) = metadata {
          if let status = value.metadataStatus[slug], status != 200 {
            return try ChatHTTPResponse.accessFailure(status, message: "Permission request failed")
          }
          let permissions = items.filter { $0["connectorSlug"] == slug }.map {
            ["name": $0["permission"]!, "description": "Use \($0["permission"]!)"]
          }
          return Self.response([
            "permissions": [
              "connectorSlug": slug, "label": label,
              "icon": [
                "url": "https://icons.example.invalid/\(slug).svg", "invertInDarkMode": false
              ],
              "permissionCount": permissions.count, "permissions": permissions,
              "categories": NSNull(),
              "defaultPolicy": ["permissionDefault": "ask", "unknownPolicy": "ask"]
            ]
          ])
        }
        if let permission {
          return try Self.connectorPermissions(permission, state: &value)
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
        if let continuation {
          return try Self.continueChat(continuation, state: &value)
        }
        throw URLError(.unsupportedURL)
      }
    }
  }

  private static func continueChat(
    _ continuation: (eventID: String, message: [String: Any]), state value: inout State
  ) throws -> ChatHTTPResponse {
    if try !value.events.contains(where: {
      try fixtureEventID(in: $0) == continuation.eventID
    }) {
      value.events.append(
        Self.row(
          id: continuation.eventID, sequence: value.events.count + 2,
          type: "input.prompt", payload: ["userMessage": continuation.message]))
    }
    if value.loseResumeResponseOnce {
      value.loseResumeResponseOnce = false
      throw URLError(.networkConnectionLost)
    }
    return try ChatHTTPResponse(status: 201, json: ["threadId": Self.threadID])
  }

  private enum PermissionOperation {
    case read(String)
    case patch(String, [Edit])

    init(_ request: URLRequest, items: [[String: String]]) throws {
      let path = "/api/connector-permissions"
      let slugs = Set(items.compactMap { $0["connectorSlug"] })
      if let slug = slugs.first(where: {
        matchesChatRequest(
          request, method: "GET", path: path, query: ["kind": "builtin", "connectorSlug": $0])
      }) {
        self = .read(slug)
        return
      }
      guard matchesChatRequest(request, method: "PUT", path: path),
        let body = try? JSONDecoder().decode(Body.self, from: chatRequestBody(request)),
        body.mode == "patch",
        let slug = body.target["connectorSlug"], slugs.contains(slug),
        body.target == ["kind": "builtin", "connectorSlug": slug],
        !body.grants.isEmpty,
        Set(body.grants.map(\.permission)).count == body.grants.count,
        body.grants.allSatisfy({ edit in
          items.contains(["connectorSlug": slug, "permission": edit.permission])
            && edit.action == "allow"
        })
      else { throw URLError(.unsupportedURL) }
      self = .patch(slug, body.grants)
    }
  }

  private struct Body: Decodable {
    let target: [String: String]
    let mode: String
    let grants: [Edit]
  }

  private struct Edit: Decodable {
    let permission: String
    let action: String
    let expiresIn: String?
  }

  private static func connectorPermissions(
    _ operation: PermissionOperation, state value: inout State
  ) throws -> ChatHTTPResponse {
    switch operation {
    case .read(let slug):
      if value.grantReadStatus != 200 { throw URLError(.cannotConnectToHost) }
      return Self.memberGrants(slug, grants: value.grants)
    case .patch(let slug, let edits):
      if value.failConnector == slug { throw URLError(.cannotConnectToHost) }
      Self.apply(edits, slug: slug, state: &value)
      if value.failReadbackAfterWrite { value.grantReadStatus = 503 }
      if value.loseResponseForConnector == slug {
        value.loseResponseForConnector = nil
        throw URLError(.networkConnectionLost)
      }
      return Self.memberGrants(slug, grants: value.grants)
    }
  }

  private static func apply(_ edits: [Edit], slug: String, state: inout State) {
    for edit in edits {
      let previous = state.grants.first {
        $0.connectorSlug == slug && $0.permission == edit.permission
      }
      let expiry: String?
      switch edit.expiresIn {
      case nil:
        // PATCH without a duration preserves only an existing, unexpired allow grant.
        if previous?.action == "allow", let saved = previous?.expiresAt,
          let expires = try? Date(saved, strategy: .iso8601), expires > .now
        {
          expiry = saved
        } else {
          expiry = nil
        }
      case "always": expiry = nil
      default: expiry = state.grantExpiry
      }
      state.grants.removeAll { $0.connectorSlug == slug && $0.permission == edit.permission }
      state.grants.append(
        Grant(connectorSlug: slug, permission: edit.permission, expiresAt: expiry))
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

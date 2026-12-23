import Foundation
import Synchronization

/// Permission callbacks send a text prompt to the reviewed conversation with an idempotent event ID.
func permissionContinuation(_ request: URLRequest, threadID: String) throws
  -> (eventID: String, message: [String: Any])
{
  guard matchesChatRequest(request, method: "POST", path: "/api/chat/events"),
    let body = try? JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any],
    body["threadId"] as? String == threadID,
    let id = body["clientEventId"] as? String, isAPIUUID(id),
    let sortID = body["chatThreadSortEventId"] as? String, isAPIUUID(sortID),
    let prompt = body["prompt"] as? String, !prompt.isEmpty,
    body["hasTextContent"] as? Bool == true,
    let message = body["userMessage"] as? [String: Any], message["version"] as? Int == 1,
    let parts = message["parts"] as? [[String: String]],
    parts == [["type": "text", "text": prompt]]
  else { throw URLError(.unsupportedURL) }
  return (id.lowercased(), message)
}

/// External API fixture shared by data-boundary and native transcript tests.
public final class PermissionHTTPFixture: Sendable {
  public static let threadID = "61000000-0000-4000-8000-000000000002"
  public static let messageID = "61000000-0000-4000-8000-000000000003"
  public struct State: Sendable {
    public var grants = "[]"
    public var missingMetadata = false
    public var metadataStatus = 200
    public var permission = "mail.send"
    public var defaultPolicy = "ask"
    public var metadataThreadID = PermissionHTTPFixture.threadID
    public var failApplyOnce = false
    public var loseApplyResponseOnce = false
    public var loseResumeResponseOnce = false
    public var requests: [URLRequest] = []
    public var events: [String] = []
    public init() {}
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

  public static func actionURL(
    action: String = "allow", permission: String = "mail.send", callback: Bool = true,
    duration: String = "1h"
  ) -> String {
    "/connectors/permissions?orgId=\(ChatHTTPFixture.workspaceID)&userId=\(ChatHTTPFixture.userID)"
      + "&connectorSlug=gmail&permission=\(permission)&action=\(action)&expiresIn=\(duration)"
      + (callback ? "&threadId=\(threadID)&callbackPrompt=Continue%20after%20permission" : "")
  }

  public static func isPermissionRead(_ request: URLRequest) -> Bool {
    matchesChatRequest(
      request, method: "GET", path: "/api/connector-permissions",
      query: ["kind": "builtin", "connectorSlug": "gmail"])
      || matchesChatRequest(
        request, method: "GET", path: "/api/connector-catalog/gmail/permissions")
  }

  public init(
    message: String? = nil, initial: State = State(),
    onUnhandledRequest: @escaping @Sendable (String) -> Void,
    beforeRequest: @escaping @Sendable (URLRequest) async -> Void = { _ in }
  ) {
    let state = ServerState(initial)
    self.state = state
    let message = message ?? Self.actionURL()
    http = ChatHTTPFixture(onUnhandledRequest: onUnhandledRequest) { request in
      var request = request
      request.httpBody = chatRequestBody(request)
      let path = request.url!.path
      let threadPath = "/api/chat-threads/\(Self.threadID)"
      let permissionRead = Self.isPermissionRead(request)
      let permissionWrite = matchesChatRequest(
        request, method: "PUT", path: "/api/connector-permissions")
      let isPermissionRoute =
        path == "/api/connector-permissions" || path == "/api/connector-catalog/gmail/permissions"
      if isPermissionRoute {
        guard permissionRead || permissionWrite else { throw URLError(.unsupportedURL) }
      }
      let grant =
        permissionWrite
        ? try Self.permissionGrant(request, permission: state.withLock { $0.permission }) : nil
      let summary =
        path == threadPath + "/activity-summary" ? try Self.activitySummaryResponse(request) : nil
      let continuation =
        path == "/api/chat/events"
        ? try permissionContinuation(request, threadID: Self.threadID) : nil
      let followup =
        path == threadPath + "/followup"
        ? try unavailableFollowupResponse(request, threadID: Self.threadID) : nil
      let history: ChatHTTPResponse?
      if path == threadPath + "/event-rows" {
        let initial = Self.row(
          id: Self.messageID, sequence: 1, type: "output.message", payload: ["content": message])
        history = try chatEventRowsResponse(
          request, threadID: Self.threadID, rows: [initial] + state.withLock { $0.events })
      } else {
        history = nil
      }
      guard
        permissionRead || grant != nil || summary != nil || followup != nil || continuation != nil
          || history != nil
          || [threadPath, threadPath + "/event-snapshot", threadPath + "/metadata"].contains(
            where: {
              matchesChatRequest(request, method: "GET", path: $0)
            })
      else { throw URLError(.unsupportedURL) }
      await beforeRequest(request)
      try Task.checkCancellation()
      return try state.withLock { value in
        value.requests.append(request)
        if let summary { return summary }
        if let followup { return followup }
        if let history { return history }
        if request.httpMethod == "GET", path == threadPath + "/metadata" {
          return ChatHTTPResponse.threadMetadata(id: value.metadataThreadID)
        }
        if permissionRead {
          if path == "/api/connector-permissions" {
            return Self.memberPermissions(grants: value.grants)
          }
          if value.metadataStatus != 200 {
            return try ChatHTTPResponse.accessFailure(
              value.metadataStatus, message: "Permission metadata failed")
          }
          if value.missingMetadata {
            return ChatHTTPResponse(
              status: 404, errorCode: "NOT_FOUND", message: "Metadata unavailable")
          }
          return ChatHTTPResponse(
            body: """
              {"permissions":{"connectorSlug":"gmail","label":"Gmail","permissionCount":1,
               "icon":{"url":"https://icons.example.invalid/gmail.svg","invertInDarkMode":false},
               "permissions":[{"name":"\(value.permission)","description":"Send email from your account"}],
               "categories":null,"defaultPolicy":{"permissionDefault":"\(value.defaultPolicy)","unknownPolicy":"ask"}}}
              """)
        }
        if let grant { return try Self.apply(grant, to: &value) }
        if request.httpMethod == "GET", path == threadPath + "/event-snapshot" {
          return ChatHTTPResponse(
            status: 404,
            body:
              "{\"error\":{\"code\":\"CHAT_EVENT_SNAPSHOT_NOT_FOUND\",\"message\":\"No snapshot\"}}"
          )
        }
        if request.httpMethod == "GET", path == threadPath {
          return ChatHTTPResponse(body: "{\"lastReadAt\":null}")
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
          id: continuation.eventID, sequence: value.events.count + 2, type: "input.prompt",
          payload: ["userMessage": continuation.message]))
    }
    if value.loseResumeResponseOnce {
      value.loseResumeResponseOnce = false
      throw URLError(.networkConnectionLost)
    }
    return try ChatHTTPResponse(status: 201, json: ["threadId": Self.threadID])
  }

  private static func activitySummaryResponse(_ request: URLRequest) throws -> ChatHTTPResponse {
    guard request.httpMethod == "POST", request.url?.query == nil,
      let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request)),
      let runID = body["runId"], isAPIUUID(runID)
    else { throw URLError(.unsupportedURL) }
    return ChatHTTPResponse(body: #"{"runId":"\#(runID)","status":"ineligible","messages":[]}"#)
  }

  private struct Grant {
    let permission: String
    let action: String
    let expiresIn: String?
  }

  private static func permissionGrant(_ request: URLRequest, permission: String) throws -> Grant {
    guard
      let body = try? JSONSerialization.jsonObject(with: chatRequestBody(request))
        as? [String: Any],
      Set(body.keys) == ["target", "mode", "grants"], body["mode"] as? String == "patch",
      body["target"] as? [String: String] == ["kind": "builtin", "connectorSlug": "gmail"],
      let grants = body["grants"] as? [[String: String]], grants.count == 1,
      let grant = grants.first, grant["permission"] == permission, let action = grant["action"]
    else { throw URLError(.unsupportedURL) }
    switch action {
    case "allow":
      guard let duration = grant["expiresIn"], ["1h", "24h", "7d", "always"].contains(duration),
        grant.count == 3
      else { throw URLError(.unsupportedURL) }
    case "deny":
      guard grant.count == 2 else { throw URLError(.unsupportedURL) }
    default: throw URLError(.unsupportedURL)
    }
    return Grant(permission: permission, action: action, expiresIn: grant["expiresIn"])
  }

  private static func apply(_ grant: Grant, to value: inout State) throws -> ChatHTTPResponse {
    if value.failApplyOnce {
      value.failApplyOnce = false
      throw URLError(.cannotConnectToHost)
    }
    value.grants = Self.grant(
      action: grant.action, permission: grant.permission,
      expiration: grant.action == "deny" || grant.expiresIn == "always"
        ? nil : "2099-01-01T00:00:00Z")
    if value.loseApplyResponseOnce {
      value.loseApplyResponseOnce = false
      throw URLError(.networkConnectionLost)
    }
    return Self.memberPermissions(grants: value.grants)
  }

  private static func memberPermissions(grants: String) -> ChatHTTPResponse {
    ChatHTTPResponse(
      body: "{\"target\":{\"kind\":\"builtin\",\"connectorSlug\":\"gmail\"},\"grants\":\(grants)}")
  }

  public static func grant(
    action: String = "allow", permission: String = "mail.send", expiration: String? = nil
  ) -> String {
    "[{\"permission\":\"\(permission)\",\"action\":\"\(action)\",\"expiresAt\":\(expiration.map { "\"\($0)\"" } ?? "null")}]"
  }

  private static func row(
    id: String, sequence: Int, type: String, payload: [String: Any]
  ) -> String {
    let encoded = try! JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys])
    return """
      {"id":"\(id)","chatThreadId":"\(threadID)","runId":"61000000-0000-4000-8000-000000000004","seqId":\(sequence),"createdAt":"2026-10-20T00:00:00Z","eventType":"\(type)","payload":\(String(data: encoded, encoding: .utf8)!)}
      """
  }
}

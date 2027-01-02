import Foundation
import Synchronization

/// Stateful external contracts shared by native account, command and permission tests.
public final class ConnectorAccessHTTPFixture: Sendable {
  private typealias FixtureData = ConnectorHTTPFixtures
  public struct Grant: Codable, Sendable {
    var id = UUID().uuidString
    public let permission: String
    public let action: String
    public let expiresAt: String?
    public init(permission: String, action: String, expiresAt: String? = nil) {
      self.permission = permission
      self.action = action
      self.expiresAt = expiresAt
    }
    enum CodingKeys: String, CodingKey { case permission, action, expiresAt }
    public func encode(to encoder: any Encoder) throws {
      var values = encoder.container(keyedBy: CodingKeys.self)
      try values.encode(permission, forKey: .permission)
      try values.encode(action, forKey: .action)
      try values.encode(expiresAt, forKey: .expiresAt)
    }
  }
  public struct State: Sendable {
    public var custom = false
    public var hasPermissions = true
    public var accountIDs = [FixtureData.accountID, FixtureData.siblingID]
    public var enabled = [FixtureData.accountID: true, FixtureData.siblingID: false]
    public var defaultID: String? = FixtureData.accountID
    public var grants: [Grant] = []
    public var rejectPolicyOnce = false
    var syncSeq = 1
    var policies: [String: Policy] = [:]
    var threadIDs: Set<String> = [FixtureData.threadID]
    public var requests: [URLRequest] = []
    public init() {}
  }
  public final class ServerState: Sendable {
    private let value: Mutex<State>
    init(_ initial: State) { value = Mutex(initial) }
    public func withLock<T>(_ operation: (inout State) throws -> T) rethrows -> T {
      try value.withLock { try operation(&$0) }
    }
  }
  public let state: ServerState
  public let http: ChatHTTPFixture

  public init(initial: State = State(), onUnhandledRequest: @escaping @Sendable (String) -> Void) {
    let state = ServerState(initial)
    self.state = state
    http = ChatHTTPFixture(onUnhandledRequest: onUnhandledRequest) { request in
      var request = request
      request.httpBody = chatRequestBody(request)
      return try state.withLock { value in
        let response = try Self.respond(request, state: &value)
        value.requests.append(request)
        return response
      }
    }
  }

  private struct Target: Codable, Equatable {
    let kind: String
    let connectorSlug: String?
    let customConnectorId: String?
  }
  struct Policy: Encodable, Sendable {
    let connectionId: String
    let allowed: Bool
    let enabled: Bool
    let expiresAt: String?
  }

  private static func policy(_ id: String, state: State) -> Policy {
    let enabled = state.enabled[id] == true
    return state.policies[id]
      ?? Policy(connectionId: id, allowed: enabled, enabled: enabled, expiresAt: nil)
  }

  private static func updatePolicy(
    _ request: URLRequest, id: String, state: inout State
  ) throws -> ChatHTTPResponse {
    struct Body: Decodable {
      let target: Target
      let policy: String
    }
    let choice = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
    guard choice.target == target(state), state.accountIDs.contains(id) else {
      return error(403, "Policy unavailable")
    }
    if state.rejectPolicyOnce {
      state.rejectPolicyOnce = false
      return error(403, "Account access change rejected")
    }
    let allowed = choice.policy != "deny"
    let expiry: String?
    switch choice.policy {
    case "allow-1h", "allow-24h", "allow-7d": expiry = "2099-01-01T00:00:00.000Z"
    case "allow-always", "deny": expiry = nil
    default: return error(400, "Unknown policy")
    }
    let result = Policy(connectionId: id, allowed: allowed, enabled: allowed, expiresAt: expiry)
    state.policies[id] = result
    state.syncSeq += 1
    return ChatHTTPResponse(body: try json(result))
  }

  private static func target(_ state: State) -> Target {
    state.custom
      ? Target(kind: "custom", connectorSlug: nil, customConnectorId: FixtureData.customID)
      : Target(kind: "builtin", connectorSlug: "slack", customConnectorId: nil)
  }
  private static func json<T: Encodable>(_ value: T) throws -> String {
    try JSONEncoder().encodeString(value)
  }
  private static func account(_ id: String, state: State) -> String {
    FixtureData.account(
      id: id, custom: state.custom, isDefault: state.defaultID == id,
      label: id == FixtureData.accountID ? "Work account" : "Personal account")
  }
  private static func repairDefault(_ state: inout State) {
    if state.defaultID.flatMap({ state.enabled[$0] }) != true {
      state.defaultID = state.accountIDs.first { state.enabled[$0] == true }
    }
  }
  private static func overview(state: State) throws -> String {
    let enabled = state.accountIDs.filter { policy($0, state: state).enabled }
    let rows = state.accountIDs.map { id in
      return """
        {"connectionId":"\(id)","displayName":"Account","enabled":\(enabled.contains(id))}
        """
    }.joined(separator: ",")
    let label = state.custom ? "Internal" : "Slack"
    return """
      {"target":\(try json(target(state))),"accounts":[\(rows)],"label":"\(label)","icon":null,"hasPermissions":\(!state.custom && state.hasPermissions)}
      """
  }

  private static func overviewResponse(
    _ request: URLRequest, state: State
  ) throws -> ChatHTTPResponse {
    let path = "/api/connector-account-access"
    if matchesChatRequest(request, method: "GET", path: path) {
      return ChatHTTPResponse(body: "[\(try overview(state: state))]")
    }
    if matchesChatRequest(request, method: "GET", path: path, query: ["directorySlugs": ""]) {
      return ChatHTTPResponse(body: state.custom ? "[\(try overview(state: state))]" : "[]")
    }
    guard !state.custom, !state.accountIDs.isEmpty,
      matchesChatRequest(request, method: "GET", path: path, query: ["directorySlugs": "slack"])
    else { throw URLError(.unsupportedURL) }
    return ChatHTTPResponse(
      body: """
        [{"target":\(try json(target(state))),"label":"Slack","icon":null,
          "hasPermissions":\(state.hasPermissions),"accounts":[]}]
        """)
  }

  private static func error(_ status: Int, _ message: String) -> ChatHTTPResponse {
    ChatHTTPResponse(
      status: status, errorCode: status == 400 ? "BAD_REQUEST" : "FORBIDDEN", message: message)
  }

  private static func connectionsResponse(
    query: [URLQueryItem], queriedTarget: Target, state: State
  ) -> ChatHTTPResponse {
    guard queriedTarget == target(state) else { return error(403, "Wrong connector") }
    let search = query.first { $0.name == "search" }?.value ?? ""
    let accounts = state.accountIDs.map { account($0, state: state) }.filter {
      search.isEmpty || $0.localizedCaseInsensitiveContains(search)
    }
    let current = state.defaultID.map { account($0, state: state) } ?? "null"
    return ChatHTTPResponse(
      body:
        "{\"connections\":[\(accounts.joined(separator: ","))],\"defaultConnection\":\(current),\"nextCursor\":null}"
    )
  }

  private static func permissionsResponse(
    _ request: URLRequest, method: String, queriedTarget: Target, state: inout State
  ) throws -> ChatHTTPResponse {
    guard method == "GET" || method == "PUT" else { throw URLError(.unsupportedURL) }
    if method == "GET", queriedTarget != target(state) { return error(403, "Wrong connector") }
    if method == "PUT" {
      struct Edit: Decodable {
        let permission: String
        let action: String
        let expiresIn: String?
      }
      struct Body: Decodable {
        let target: Target
        let mode: String
        let grants: [Edit]
      }
      let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
      guard body.target == target(state) else { return error(403, "Wrong connector") }
      guard ["patch", "replace"].contains(body.mode),
        Set(body.grants.map(\.permission)).count == body.grants.count,
        body.grants.allSatisfy({ edit in
          !edit.permission.isEmpty
            && ((edit.action == "deny" && edit.expiresIn == nil)
              || (edit.action == "allow"
                && ["1h", "24h", "7d", "always"].contains(edit.expiresIn ?? "")))
        })
      else { throw URLError(.unsupportedURL) }
      let previous = state.grants
      if body.mode == "replace" { state.grants = [] }
      for edit in body.grants {
        state.grants.removeAll { $0.permission == edit.permission }
        var grant = Grant(
          permission: edit.permission, action: edit.action,
          expiresAt: edit.action == "allow" && edit.expiresIn != "always"
            ? "2099-01-01T00:00:00.000Z" : nil)
        if let existing = previous.first(where: { $0.permission == edit.permission }) {
          grant.id = existing.id
        }
        state.grants.append(grant)
      }
      state.syncSeq += 1
    }
    return ChatHTTPResponse(
      body: "{\"target\":\(try json(target(state))),\"grants\":\(try json(state.grants))}")
  }

  private static func createThreadResponse(_ request: URLRequest, state: inout State) throws
    -> ChatHTTPResponse
  {
    struct Body: Decodable { let clientThreadId: String }
    let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
    let id = body.clientThreadId.lowercased()
    state.threadIDs.insert(id)
    return ChatHTTPResponse(
      status: 201,
      body: "{\"id\":\"\(id)\",\"createdAt\":\"2026-11-03T00:00:00Z\",\"selectedModel\":null}")
  }

  private static func threadResponse(
    parts: [String]
  ) -> ChatHTTPResponse? {
    let id = parts[2]
    if parts[3] == "metadata" {
      return ChatHTTPResponse(
        body: FixtureData.metadata.replacingOccurrences(of: FixtureData.threadID, with: id))
    }
    return nil
  }

  private static func catalogResponse(path: String) -> ChatHTTPResponse? {
    if path == "/api/connector-catalog/slack" {
      return ChatHTTPResponse(body: FixtureData.catalog())
    }
    if path == "/api/custom-connectors/\(FixtureData.customID)" {
      return ChatHTTPResponse(body: FixtureData.custom())
    }
    if path == "/api/connector-catalog/slack/permissions" {
      return ChatHTTPResponse(
        body: """
          {"permissions":{"connectorSlug":"slack","label":"Slack","permissionCount":2,
           "icon":{"url":"https://icons.example.invalid/slack.svg","invertInDarkMode":false},
           "permissions":[{"name":"read","description":"Read messages"},{"name":"write","description":"Send messages"}],
           "defaultPolicy":{"permissionDefault":"ask","permissionOverrides":{},"unknownPolicy":"ask"},
           "categories":null}}
          """)
    }
    return nil
  }

  private static func respond(
    _ request: URLRequest, state: inout State
  ) throws -> ChatHTTPResponse {
    let path = request.url!.path
    let method = request.httpMethod ?? "GET"
    let parts = path.split(separator: "/").map(String.init)
    let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems ?? []
    let queriedTarget = Target(
      kind: query.first { $0.name == "kind" }?.value ?? "",
      connectorSlug: query.first { $0.name == "connectorSlug" }?.value,
      customConnectorId: query.first { $0.name == "customConnectorId" }?.value)
    if method == "GET", path == "/api/connector-sync" {
      return try connectorSyncResponse(state: state)
    }
    if method == "GET", path == "/api/connector-account-access" {
      return try overviewResponse(request, state: state)
    }
    if method == "GET", path == "/api/remotes/overview" {
      return ChatHTTPResponse(
        body:
          "{\"computerUseHosts\":[],\"cloudBrowserAvailable\":true,\"cloudBrowserEnabledByDefault\":false,\"sshHosts\":[],\"vncHosts\":[]}"
      )
    }
    if method == "GET", let response = catalogResponse(path: path) { return response }
    if matchesChatRequest(
      request, method: "POST", path: "/api/connector-accounts/inspect",
      query: ["includeSetup": "true"])
    {
      return try inspectWithSetupResponse(request, state: state)
    }
    if matchesChatRequest(request, method: "POST", path: "/api/connector-accounts/inspect") {
      try FixtureData.validateManagedInspection(request)
      return ChatHTTPResponse(body: FixtureData.managedInspection())
    }
    if method == "GET", path == "/api/connector-accounts/connections" {
      return connectionsResponse(query: query, queriedTarget: queriedTarget, state: state)
    }
    if method == "GET", parts.count == 3, path == "/api/connector-accounts/\(parts[2])",
      state.accountIDs.contains(parts[2])
    {
      guard queriedTarget == target(state) else { return error(403, "Wrong connector") }
      return ChatHTTPResponse(body: account(parts[2], state: state))
    }
    if let response = try policyResponse(
      request, parts: parts, queriedTarget: queriedTarget, state: &state)
    {
      return response
    }
    if (method == "POST" && path == "/api/connectors/slack/no-auth")
      || (method == "PUT" && path == "/api/custom-connectors/\(FixtureData.customID)/values")
    {
      state.accountIDs.append(FixtureData.accountID)
      state.enabled[FixtureData.accountID] = true
      repairDefault(&state)
      state.syncSeq += 1
      return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
    }
    if path == "/api/connector-permissions" {
      return try permissionsResponse(
        request, method: method, queriedTarget: queriedTarget, state: &state)
    }
    if path == "/api/chat-threads", method == "POST" {
      return try createThreadResponse(request, state: &state)
    }
    if method == "GET", parts.count == 4, state.threadIDs.contains(parts[2]),
      path == "/api/chat-threads/\(parts[2])/\(parts[3])"
    {
      if let response = threadResponse(parts: parts) {
        return response
      }
    }
    if method == "POST", path == "/api/chat/events" {
      struct Body: Decodable { let threadId: String }
      let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
      guard state.threadIDs.contains(body.threadId.lowercased()) else {
        throw URLError(.unsupportedURL)
      }
      return ChatHTTPResponse(status: 201, body: "{\"threadId\":\"\(body.threadId)\"}")
    }
    if let response = ModelHTTPFixtures.matchingResponse(request) { return response }
    throw URLError(.unsupportedURL)
  }

  private static func policyResponse(
    _ request: URLRequest, parts: [String], queriedTarget: Target, state: inout State
  ) throws -> ChatHTTPResponse? {
    switch request.url?.path {
    case "/api/connector-account-access/policies" where request.httpMethod == "GET":
      guard queriedTarget == target(state) else {
        return error(403, "Policy unavailable")
      }
      return ChatHTTPResponse(body: try json(state.accountIDs.map { policy($0, state: state) }))
    default:
      guard parts.count == 4 else { return nil }
      let id = parts[2]
      // Compare the whole path: segment checks alone would accept another prefix or empty segments.
      switch (request.httpMethod, request.url?.path) {
      case ("PUT", "/api/connector-account-access/\(id)/policy"):
        return try updatePolicy(request, id: id, state: &state)
      default:
        return nil
      }
    }
  }

  private static func connectorSyncResponse(state: State) throws -> ChatHTTPResponse {
    if state.custom {
      let empty = #"{"throughSeq":0,"reset":true,"upserts":[],"deletes":[]}"#
      return ChatHTTPResponse(
        body: """
          {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
          "accounts":\(empty),"permissions":\(empty)}
          """)
    }
    let accountRows = try state.accountIDs.enumerated().map { index, id in
      let item = policy(id, state: state)
      return try FixtureData.syncedAccount(
        id: id, slug: "slack",
        label: id == FixtureData.accountID ? "Work account" : "Personal account",
        isDefault: state.defaultID == id, allowed: item.allowed, expiresAt: item.expiresAt,
        createdAt: String(format: "2026-01-%02dT00:00:00Z", index + 1))
    }
    let grantRows = state.grants.map { grant -> [String: Any] in
      [
        "id": grant.id,
        "connectorSlug": "slack",
        "permission": grant.permission,
        "action": grant.action,
        "expiresAt": grant.expiresAt as Any? ?? NSNull()
      ]
    }
    return ChatHTTPResponse(
      body: """
        {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
        "accounts":{"throughSeq":\(state.syncSeq),"reset":true,"upserts":[\(accountRows.joined(separator: ","))],"deletes":[]},
        "permissions":{"throughSeq":\(state.syncSeq),"reset":true,"upserts":\(try JSONSerialization.string(withJSONObject: grantRows)),"deletes":[]}}
        """)
  }

  private static func inspectWithSetupResponse(
    _ request: URLRequest, state: State
  ) throws -> ChatHTTPResponse {
    struct Selection: Decodable {
      let connectionId: String
      let target: Target
    }
    struct Body: Decodable { let selections: [Selection] }
    let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
    let expected = target(state)
    let results = body.selections.map { selection -> [String: Any] in
      var targetObj = ["kind": selection.target.kind]
      if let slug = selection.target.connectorSlug { targetObj["connectorSlug"] = slug }
      if let id = selection.target.customConnectorId { targetObj["customConnectorId"] = id }
      let id = selection.connectionId
      guard selection.target == expected, state.accountIDs.contains(id) else {
        return ["kind": "unavailable", "connectionId": id, "target": targetObj]
      }
      return FixtureData.availableInspection(
        id: id, target: targetObj, authMethod: "oauth", scopeMismatch: state.custom ? nil : false,
        displayName: id == FixtureData.accountID ? "Work account" : "Personal account")
    }
    return ChatHTTPResponse(
      body: try JSONSerialization.string(withJSONObject: ["results": results]))
  }
}

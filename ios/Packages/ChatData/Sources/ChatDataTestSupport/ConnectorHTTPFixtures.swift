import Foundation

public enum ConnectorHTTPFixtures {
  public static let threadID = "98000000-0000-4000-8000-000000000002"
  public static let accountID = "98000000-0000-4000-8000-000000000003"
  public static let siblingID = "98000000-0000-4000-8000-000000000004"
  public static let attemptID = "98000000-0000-4000-8000-000000000005"
  public static let customID = "98000000-0000-4000-8000-000000000006"
  public static let metadata = ChatHTTPResponse.threadMetadata(id: threadID).body
  public static func account(
    id: String = accountID, custom: Bool = false, connected: Bool = true,
    reconnectReason: String? = nil, isDefault: Bool = true, label: String = "Work account",
    missingRequiredFieldsJSON: String = "[]", scopeMismatch: Bool = false
  ) -> String {
    let target =
      custom
      ? "{\"kind\":\"custom\",\"customConnectorId\":\"\(customID)\"}"
      : "{\"kind\":\"builtin\",\"connectorSlug\":\"slack\"}"
    let reason = reconnectReason.map { "\"\($0)\"" } ?? "null"
    return """
      {"id":"\(id)","target":\(target),"authMethod":"oauth","displayName":"\(label)","isDefault":\(isDefault),"externalEmail":"work@example.invalid","externalUsername":null,"externalId":null,"oauthScopes":null,"scopeMismatch":\(scopeMismatch),"connectionStatus":"\(connected ? "connected" : "reconnect-required")","reconnectReason":\(reason),"tokenExpiresAt":null,"missingRequiredFields":\(missingRequiredFieldsJSON),"configuredFieldKeys":[],"createdAt":"2026-10-21T00:00:00Z","updatedAt":"2026-10-21T00:00:00Z"}
      """
  }
  public static func catalog(
    grantKind: String = "none", slug: String = "slack", manualFieldsJSON: String = "[]",
    startOptionsJSON: String = "[]", withManualAlternative: Bool = false
  ) -> String {
    let singleMethod = grantKind == "auth-code" && !withManualAlternative ? #""oauth""# : "null"
    let alternative =
      withManualAlternative
      ? """
      ,{"id":"token","label":"Token","description":null,"grantKind":"manual","supportsRefresh":false,
        "manualFields":[{"id":"key","label":"Key","inputType":"password","required":true,"placeholder":null}],
        "startOptions":[]}
      """
      : ""
    return """
      {"connector":{"slug":"\(slug)","label":"Slack","description":"Read messages",
       "icon":{"url":"https://icons.example.invalid/\(slug).svg","invertInDarkMode":false},
       "category":"communication","generation":[],"tags":[],"connectNotice":null,
       "authMethods":[{"id":"oauth","label":"Sign in","description":null,"grantKind":"\(grantKind)",
                       "supportsRefresh":false,"manualFields":\(manualFieldsJSON),"startOptions":\(startOptionsJSON)}\(alternative)],
       "permissionSummary":{"hasPermissions":true,"permissionCount":2,"hasCategories":false,
                            "hasDefaultPolicyOverrides":false},
       "singleAuthCodeAuthMethodId":\(singleMethod)}}
      """
  }

  public static func custom(
    mode: String = "none", fieldsJSON: String = "[]", connectionID: String? = nil
  ) -> String {
    let receipt = connectionID.map { #","connectionId":"\#($0)""# } ?? ""
    return """
      {"id":"\(customID)","slug":"_internal","displayName":"Internal service","kind":"http",
       "authMode":"\(mode)","prefixTemplates":["https://internal.example.invalid/"],
       "permissionBundleRef":null,"fields":\(fieldsJSON),"headerInjections":[],"queryInjections":[],
       "storageVersion":1,"createdAt":"2026-10-21T00:00:00Z","updatedAt":"2026-10-21T00:00:00Z"\(receipt)}
      """
  }
  public static func response(
    _ request: URLRequest, connected: Bool = true,
    grantKind: String = "none", customMode: String = "none"
  ) throws -> ChatHTTPResponse? {
    let path = request.url?.path ?? ""
    if request.httpMethod == "POST", path == "/api/chat/events" {
      // A connector continuation must reach the conversation that requested the action.
      try requireChatEventTarget(request, threadID: threadID)
      return ChatHTTPResponse(status: 201, body: "{\"threadId\":\"\(threadID)\"}")
    }
    guard request.httpMethod == "GET" else { return nil }
    if path == "/api/chat-threads/\(threadID)/metadata" { return ChatHTTPResponse(body: metadata) }
    if path == "/api/connector-catalog/slack" {
      return ChatHTTPResponse(body: catalog(grantKind: grantKind))
    }
    if path == "/api/custom-connectors" {
      return ChatHTTPResponse(body: "{\"connectors\":[\(custom(mode: customMode))]}")
    }
    if path == "/api/custom-connectors/\(customID)" {
      return ChatHTTPResponse(body: custom(mode: customMode))
    }
    if path == "/api/connector-accounts/connections"
      || path == "/api/connector-accounts/\(accountID)"
    {
      let query =
        request.url.flatMap {
          URLComponents(url: $0, resolvingAgainstBaseURL: false)
        }?.queryItems ?? []
      let kind = query.first { $0.name == "kind" }?.value
      guard kind == "builtin" || kind == "custom" else { return nil }
      let custom = kind == "custom"
      let key = custom ? "customConnectorId" : "connectorSlug"
      guard query.first(where: { $0.name == key })?.value == (custom ? customID : "slack")
      else { return nil }
      if path == "/api/connector-accounts/\(accountID)" {
        return ChatHTTPResponse(body: account(custom: custom, connected: connected))
      }
      let defaultAccount = connected ? account(custom: custom) : "null"
      return ChatHTTPResponse(
        body: """
          {"connections":\(connected ? "[\(defaultAccount)]" : "[]"),"nextCursor":null,"defaultConnection":\(defaultAccount)}
          """)
    }
    return nil
  }

  public static func composerOverview(label: String = "Slack") -> String {
    """
    [{"target":{"kind":"builtin","connectorSlug":"slack"},"label":"\(label)","hasPermissions":false,
      "accounts":[{"connectionId":"\(accountID)","enabled":true}]}]
    """
  }

  public static let managedOverview = """
    [{"target":{"kind":"builtin","connectorSlug":"slack"},"label":"Slack","hasPermissions":true,
      "icon":{"url":"https://example.invalid/slack.svg","invertInDarkMode":true},
      "accounts":[
        {"connectionId":"\(accountID)","displayName":"Work","enabled":false},
        {"connectionId":"\(siblingID)","displayName":"Personal","enabled":false}]},
     {"target":{"kind":"custom","customConnectorId":"\(customID)"},"label":"Custom","hasPermissions":false,
      "accounts":[]}]
    """

  public static func matchesBuiltinRead(_ request: URLRequest, path: String, slug: String) -> Bool {
    guard request.httpMethod == "GET", let url = request.url, url.path == path,
      let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems
    else { return false }
    return query.first(where: { $0.name == "kind" })?.value == "builtin"
      && query.first(where: { $0.name == "connectorSlug" })?.value == slug
  }

  public static func syncedAccount(
    id: String, slug: String, label: String, authMethod: String = "oauth",
    isDefault: Bool = true, allowed: Bool = true, expiresAt: String? = nil,
    createdAt: String = "2026-01-01T00:00:00Z"
  ) throws -> String {
    try JSONSerialization.string(withJSONObject: [
      "id": id, "connectorSlug": slug, "displayName": label, "authMethod": authMethod,
      "externalEmail": NSNull(), "externalUsername": NSNull(), "externalId": NSNull(),
      "isDefault": isDefault, "chatAccessAllowed": allowed,
      "chatAccessExpiresAt": expiresAt as Any? ?? NSNull(),
      "needsReconnect": false, "reconnectReason": NSNull(),
      "createdAt": createdAt, "updatedAt": createdAt
    ])
  }

  public static func permissionCatalog(
    slug: String, label: String, permissions: [[String: String]], unknownPolicy: String = "ask"
  ) throws -> ChatHTTPResponse {
    let detail: [String: Any] = [
      "connectorSlug": slug, "label": label,
      "icon": ["url": "https://icons.example.invalid/\(slug).svg", "invertInDarkMode": false],
      "permissionCount": permissions.count, "permissions": permissions, "categories": NSNull(),
      "defaultPolicy": ["permissionDefault": "ask", "unknownPolicy": unknownPolicy]
    ]
    return ChatHTTPResponse(
      body: try JSONSerialization.string(withJSONObject: ["permissions": detail]))
  }

  /// A single-account scenario must not acknowledge a different selection or an extra one.
  public static func inspectAccount(
    _ request: URLRequest, id: String, slug: String, authMethod: String = "oauth",
    scopeMismatch: Bool? = nil
  ) throws -> ChatHTTPResponse {
    let target = ["kind": "builtin", "connectorSlug": slug]
    let selection: [String: Any] = ["connectionId": id, "target": target]
    let query = scopeMismatch == nil ? [:] : ["includeSetup": "true"]
    guard
      matchesChatRequest(
        request, method: "POST", path: "/api/connector-accounts/inspect", query: query),
      let body = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSDictionary,
      body.isEqual(to: ["selections": [selection]])
    else { throw URLError(.unsupportedURL) }
    let result = availableInspection(
      id: id, target: target, authMethod: authMethod, scopeMismatch: scopeMismatch)
    return ChatHTTPResponse(
      body: try JSONSerialization.string(withJSONObject: ["results": [result]]))
  }

  static func availableInspection(
    id: String, target: [String: String], authMethod: String, scopeMismatch: Bool?,
    displayName: String? = nil
  ) -> [String: Any] {
    var result: [String: Any] = [
      "kind": "available", "connectionId": id, "target": target, "authMethod": authMethod,
      "displayName": displayName as Any? ?? NSNull(),
      "externalId": NSNull(), "externalUsername": NSNull(), "externalEmail": NSNull(),
      "connectionStatus": "connected", "reconnectReason": NSNull(),
      "missingRequiredFields": [], "configuredFieldKeys": []
    ]
    if let scopeMismatch {
      result["setup"] =
        [
          "scopeMismatch": scopeMismatch, "tokenExpiresAt": NSNull(), "oauthScopes": NSNull()
        ] as [String: Any]
    }
    return result
  }

  public static func validateManagedInspection(_ request: URLRequest) throws {
    struct Selection: Decodable {
      let target: [String: String]
      let connectionId: String
    }
    struct Body: Decodable { let selections: [Selection] }
    let selections = try JSONDecoder().decode(Body.self, from: chatRequestBody(request)).selections
    guard selections.count == 2, Set(selections.map(\.connectionId)) == [accountID, siblingID],
      selections.allSatisfy({ $0.target == ["kind": "builtin", "connectorSlug": "slack"] })
    else { throw URLError(.unsupportedURL) }
  }

  public static func managedInspection(
    kind: String = "available", slug: String = "slack"
  ) -> String {
    let status = kind == "available" ? #","connectionStatus":"reconnect-required""# : ""
    return """
      {"results":[
        {"kind":"available","connectionId":"\(accountID)",
         "target":{"kind":"builtin","connectorSlug":"slack"},"connectionStatus":"connected"},
        {"kind":"\(kind)","connectionId":"\(siblingID)",
         "target":{"kind":"builtin","connectorSlug":"\(slug)"}\(status)}]}
      """
  }

}

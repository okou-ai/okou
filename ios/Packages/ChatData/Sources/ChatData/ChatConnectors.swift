import CryptoKit
import Foundation

public struct ChatConnectorAccount: Decodable, Equatable, Sendable, Identifiable {
  public let id: String
  public let target: ChatConnectorTarget
  public let authMethod: String
  public let displayName: String?
  public let externalEmail: String?
  public let externalUsername: String?
  public let externalId: String?
  public let connectionStatus: String
  public let scopeMismatch: Bool?
  public let reconnectReason: String?
  public let missingRequiredFields: [String]?
  public var label: String {
    displayName ?? externalEmail ?? externalUsername ?? externalId ?? "Account"
  }
  public var ready: Bool { connectionStatus == "connected" && scopeMismatch != true }
}

public struct ChatConnectorScopeChanges: Decodable, Equatable, Sendable {
  public let addedScopes: [String]
  public let removedScopes: [String]
}

public struct ChatConnectorMethod: Decodable, Equatable, Sendable, Identifiable {
  public let id: String
  public let label: String
  public let description: String?
  public let grantKind: String
  public let manualFields: [Field]
  public let startOptions: [StartOption]
  public struct Field: Decodable, Equatable, Sendable, Identifiable {
    public let id: String
    public let label: String
    public let required: Bool
    public let placeholder: String?
    public let inputType: String
  }
  public struct StartOption: Decodable, Equatable, Sendable, Identifiable {
    public let id: String
    public let label: String
    public let required: Bool
    public let defaultValue: String?
    public let options: [Choice]
  }
  public struct Choice: Decodable, Equatable, Sendable {
    public let value: String
    public let label: String
  }
}

public struct ChatBuiltinConnector: Decodable, Sendable {
  public let slug: String
  public let label: String
  public let description: String
  public let authMethods: [ChatConnectorMethod]
  public let connectNotice: String?
  public var icon: ChatConnectorIcon?
}
public struct ChatCustomConnector: Decodable, Sendable {
  public let id: String
  public let slug: String
  public let displayName: String
  public let fields: [Field]
  public let authMode: String
  public let permissionBundleRef: String?
  public let connected: Bool?
  public let connectedAccountId: String?
  public let oauthConfig: OAuthConfig?
  public struct OAuthConfig: Decodable, Sendable { public let providerAdapter: String }
  public struct Field: Decodable, Sendable, Identifiable {
    public let key: String
    public let label: String
    public let kind: String
    public let required: Bool
    public let description: String?
    public var id: String { key }
  }
  public var usesBrowserAuthorization: Bool { authMode == "oauth" || authMode == "automatic" }
  public var managed: Bool {
    oauthConfig?.providerAdapter == "feishu" || oauthConfig?.providerAdapter == "teams"
  }
}

public struct ChatConnectorStatus: Sendable {
  public let target: ChatConnectorTarget
  public let builtin: ChatBuiltinConnector?
  public let custom: ChatCustomConnector?
  public let account: ChatConnectorAccount?
  public let memberAccessAllowed: Bool
  public var label: String { builtin?.label ?? custom?.displayName ?? "Connector" }
  public var mutationConnectionID: String? {
    if let custom, custom.managed {
      return custom.connected == true ? custom.connectedAccountId : nil
    }
    return account?.id
  }
  public var connected: Bool {
    custom?.managed == true ? custom?.connected == true : account?.ready == true
  }
}

/// Operation receipts never identify an account through a mutable default projection.
public struct ChatConnectorReceipt: Decodable, Sendable {
  public struct NativeAppAuthorization: Decodable, Sendable {
    public let provider: String
    public let callbackUrl: URL?
    public let exchangeUrl: URL?
  }
  public let result: String?
  public let status: String?
  public let authorizationUrl: URL?
  public let nativeCallbackUrl: URL?
  public let oauthAttemptId: String?
  public let nativeAppAuthorization: NativeAppAuthorization?
  public let connectionId: String?
  public let sessionId: String?
  public let sessionToken: String?
  public let userCode: String?
  public let verificationUri: URL?
  public let verificationUriComplete: URL?
  public let expiresIn: Double?
  public let interval: Double?
  public let errorMessage: String?
  public var operatedID: String {
    get throws {
      guard let id = connectionId, UUID(uuidString: id) != nil else {
        throw APIClientError.incompatibleData
      }
      return id.lowercased()
    }
  }
}

/// A new proof belongs to a single authorization, including a new browser
/// start after an unavailable provider app. Only its digest leaves at start.
public struct ChatConnectorProof: Sendable {
  fileprivate let value: String
  public init() {
    value = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
      .base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
  }

  var binding: [String: String] {
    let digest = SHA256.hash(data: Data(value.utf8)).map { String(format: "%02x", $0) }.joined()
    return ["mode": "native", "proofHash": digest]
  }
}

public enum ChatConnectorReturn: Sendable {
  case browser(ticket: String)
  case sdk(parameters: [String: String])
}

public struct ChatConnectorService: Sendable {
  private let client: APIClient
  public init(client: APIClient) { self.client = client }

  public func status(_ action: ChatConnectorAction) async throws -> ChatConnectorStatus? {
    do {
      if let threadID = action.threadID {
        let metadata: ThreadMetadata = try await client.request(
          "/api/chat-threads/\(threadID)/metadata")
        guard metadata.id.lowercased() == threadID.lowercased() else { return nil }
      }
      return try await readStatus(action)
    } catch let error as APIClientError where error.statusCode == 404 { return nil }
  }

  private func statusAccount(
    for action: ChatConnectorAction, target: ChatConnectorTarget, exactID: String?,
    custom: ChatCustomConnector?
  ) async throws -> ChatConnectorAccount? {
    if let custom, custom.managed {
      switch action.kind {
      case .connect: return nil
      case .configuration:
        if let exactID, exactID.lowercased() != custom.connectedAccountId?.lowercased() {
          throw APIClientError.invalidResponse
        }
        return nil
      default: break
      }
    }
    if let exactID {
      return try await self.account(id: exactID, target: target)
    } else if case .configuration = action.kind {
      return nil
    } else {
      return try await defaultAccount(target: target)
    }
  }

  private func readStatus(_ action: ChatConnectorAction) async throws -> ChatConnectorStatus? {
    var builtin: ChatBuiltinConnector?
    var custom: ChatCustomConnector?
    let target: ChatConnectorTarget
    var exactID: String?
    switch action.kind {
    case .unavailable: return nil
    case .connect(let slug):
      if slug.hasPrefix("_") {
        struct List: Decodable, Sendable { let connectors: [ChatCustomConnector] }
        let list: List = try await client.request("/api/custom-connectors")
        guard let connector = list.connectors.first(where: { $0.slug == slug }) else { return nil }
        guard UUID(uuidString: connector.id) != nil else { throw APIClientError.invalidResponse }
        custom = connector
        target = .custom(connector.id)
      } else {
        target = .builtin(slug)
      }
    case .reconnect(let selectedTarget, let id), .memberApproval(let selectedTarget, let id, _):
      target = selectedTarget
      exactID = id
    case .configuration(let selectedTarget, let id):
      target = selectedTarget
      exactID = id
    }
    if let slug = target.connectorSlug {
      struct Response: Decodable, Sendable { let connector: ChatBuiltinConnector }
      let response: Response = try await client.request("/api/connector-catalog/\(slug)")
      guard response.connector.slug == slug else { throw APIClientError.invalidResponse }
      builtin = response.connector
    } else if custom == nil, let id = target.customConnectorId {
      custom = try await client.request("/api/custom-connectors/\(id)")
      guard custom?.id.lowercased() == id.lowercased() else { throw APIClientError.invalidResponse }
    }
    if case .reconnect = action.kind, custom?.managed == true { return nil }
    let account = try await statusAccount(
      for: action, target: target, exactID: exactID, custom: custom)
    if let builtin, exactID != nil || account?.ready != true,
      !builtin.authMethods.contains(where: {
        $0.grantKind != "managed" && (account == nil || $0.id == account?.authMethod)
      })
    {
      return nil
    }
    if custom?.managed == true, custom?.connected == nil { throw APIClientError.incompatibleData }
    var memberAccessAllowed = false
    if case .memberApproval = action.kind {
      let policies = try await ChatComposerAccess(client: client).accountPolicies(target: target)
      guard let policy = policies.first(where: { $0.connectionId.lowercased() == exactID }) else {
        return nil
      }
      memberAccessAllowed = policy.enabled
    }
    return ChatConnectorStatus(
      target: target, builtin: builtin, custom: custom, account: account,
      memberAccessAllowed: memberAccessAllowed)
  }

  private func defaultAccount(target: ChatConnectorTarget) async throws -> ChatConnectorAccount? {
    var query = target.query + [URLQueryItem(name: "limit", value: "1")]
    if target.connectorSlug != nil {
      query.append(URLQueryItem(name: "includeScopeMismatch", value: "true"))
    }
    let response: ChatConnectorAccounts = try await client.request(
      "/api/connector-accounts/connections", query: query)
    guard
      response.connections.allSatisfy({
        $0.target == target && UUID(uuidString: $0.id) != nil
      })
    else { throw APIClientError.invalidResponse }
    let account = response.defaultConnection
    if let account {
      guard account.target == target, UUID(uuidString: account.id) != nil else {
        throw APIClientError.invalidResponse
      }
    } else if !response.connections.isEmpty {
      throw ChatConnectorInputError.noDefaultAccount
    }
    return account
  }

  public func account(
    id: String, target: ChatConnectorTarget
  ) async throws -> ChatConnectorAccount {
    let account: ChatConnectorAccount = try await client.request(
      "/api/connector-accounts/\(id)", query: target.query)
    guard account.id.lowercased() == id.lowercased(), account.target == target else {
      throw APIClientError.invalidResponse
    }
    return account
  }
  public func scopeChanges(for status: ChatConnectorStatus) async throws
    -> ChatConnectorScopeChanges?
  {
    guard let account = status.account, account.scopeMismatch == true,
      let slug = status.target.connectorSlug
    else { return nil }
    return try await client.request(
      "/api/connector-accounts/\(account.id)/scope-diff",
      query: [URLQueryItem(name: "connectorSlug", value: slug)])
  }

  public func hasSubmittedContinuation(_ action: ChatConnectorAction) async throws -> Bool {
    guard case .memberApproval(_, _, let requestID) = action.kind, let threadID = action.threadID
    else { throw APIClientError.invalidResponse }
    return try await client.hasSubmittedInput(threadID: threadID, requestID: requestID)
  }

  public func approve(
    _ action: ChatConnectorAction, status: ChatConnectorStatus,
    duration: ChatPermissionAction.Duration = .hour
  ) async throws {
    guard case .memberApproval(let target, let id, _) = action.kind, target == status.target,
      status.account?.id.lowercased() == id.lowercased(), status.account?.ready == true
    else {
      throw APIClientError.invalidResponse
    }
    struct Body: Encodable {
      let target: ChatConnectorTarget
      let expiresIn: String?
    }
    try await client.reverify()
    let result: ChatConnectorAccountPolicy = try await client.request(
      "/api/connector-account-access/\(id)/approve", method: "POST",
      body: JSONEncoder().encode(
        Body(target: target, expiresIn: duration == .hour ? nil : duration.rawValue)))
    guard result.connectionId.lowercased() == id.lowercased(), result.enabled else {
      throw APIClientError.invalidResponse
    }
  }
  public func start(
    status: ChatConnectorStatus, method: ChatConnectorMethod?,
    values: [String: String], options: [String: String], proof: ChatConnectorProof,
    nativeAppAuthorization: Bool = false,
    nativeAppClientID: String? = nil
  ) async throws -> ChatConnectorReceipt {
    struct Account: Encodable {
      let intent: String
      let connectionId: String?
    }
    struct Body: Encodable {
      let account: Account
      let authMethod: String
      var callbackTarget: String?
      var nativeCallback: String?
      var nativeAppAuthorization: String?
      var nativeAppClientId: String?
      var completion: [String: String]?
      var values: [String: String]?
      var options: [String: String]?
    }
    try await client.reverify()
    let connectionID = status.mutationConnectionID
    let account = Account(
      intent: connectionID == nil ? "add" : "reconnect", connectionId: connectionID)
    if let slug = status.target.connectorSlug, let method {
      guard status.builtin?.authMethods.contains(method) == true,
        status.account == nil || status.account?.authMethod == method.id,
        method.hasRequiredInputs(values: values, options: options)
      else { throw ChatConnectorInputError.settingsChanged }
      let oauth = ["auth-code", "automatic", "openid-auth"].contains(method.grantKind)
      let body = Body(
        account: account, authMethod: method.id,
        callbackTarget: method.grantKind == "auth-code" ? "app" : nil,
        nativeCallback: oauth ? "ios-https" : nil,
        nativeAppAuthorization: nativeAppAuthorization && method.grantKind == "auth-code"
          ? "ios" : nil,
        nativeAppClientId: nativeAppClientID,
        completion: oauth ? proof.binding : nil,
        values: method.grantKind == "manual" ? method.manualValues(values) : nil,
        options: method.grantKind == "device-auth" ? method.deviceOptions(options) : nil)
      let data = try JSONEncoder().encode(body)
      switch method.grantKind {
      case "auth-code":
        return try await client.request(
          "/api/connectors/\(slug)/oauth/start", method: "POST", body: data)
      case "openid-auth":
        return try await client.request(
          "/api/connectors/\(slug)/openid/start", method: "POST", body: data)
      case "automatic":
        return try await client.request(
          "/api/connectors/\(slug)/automatic/start", method: "POST", body: data)
      case "none":
        return try await client.request(
          "/api/connectors/\(slug)/no-auth", method: "POST", body: data)
      case "manual":
        return try await client.request(
          "/api/connectors/\(slug)/manual-grant", method: "POST", body: data)
      case "device-auth":
        return try await client.request(
          "/api/connectors/\(slug)/oauth/device/sessions", method: "POST", body: data)
      case "external-code":
        return try await client.request(
          "/api/connectors/\(slug)/external-code/sessions", method: "POST", body: data)
      default: throw APIClientError.incompatibleData
      }
    }
    guard let custom = status.custom else { throw APIClientError.invalidResponse }
    if custom.managed && status.connected, connectionID.flatMap(UUID.init(uuidString:)) == nil {
      throw APIClientError.incompatibleData
    }
    guard custom.canSubmit(values: values, account: status.account) else {
      throw ChatConnectorInputError.settingsChanged
    }
    if custom.usesBrowserAuthorization {
      struct Body: Encodable {
        let account: Account
        let completion: [String: String]
      }
      return try await client.request(
        "/api/custom-connectors/\(custom.id)/oauth2/start", method: "POST",
        body: JSONEncoder().encode(Body(account: account, completion: proof.binding)),
        headers: ["X-Okou-Native-Connector-Callback": "ios-https"])
    }
    return try await configureCustom(custom, connectionID: connectionID, values: values)
  }
  private func configureCustom(
    _ custom: ChatCustomConnector, connectionID: String?, values: [String: String]
  ) async throws -> ChatConnectorReceipt {
    struct Account: Encodable {
      let intent: String
      let connectionId: String?
    }
    struct Body: Encodable {
      let account: Account
      let values: [ChatCustomConnector.Value]
    }
    let body = Body(
      account: Account(
        intent: connectionID == nil ? "add" : "reconnect", connectionId: connectionID),
      values: custom.submittedValues(values))
    return try await client.request(
      "/api/custom-connectors/\(custom.id)/values", method: "PUT", body: JSONEncoder().encode(body))
  }

  public func oauthCompletion(attemptID: String, target: ChatConnectorTarget) async throws
    -> String?
  {
    struct Response: Decodable, Sendable { let connectionId: String }
    do {
      let response: Response = try await client.request(
        "/api/connector-accounts/oauth-completions/\(attemptID)", query: target.query)
      guard UUID(uuidString: response.connectionId) != nil else {
        throw APIClientError.invalidResponse
      }
      return response.connectionId.lowercased()
    } catch let error as APIClientError where error.statusCode == 404 { return nil }
  }
  public func completeProviderAuthorization(
    attemptID: String, proof: ChatConnectorProof, result: ChatConnectorReturn
  ) async throws {
    struct Body: Encodable {
      let kind: String
      let attemptId: String
      let proof: String
      var ticket: String?
      var query: [String: String]?
    }
    struct Response: Decodable, Sendable {
      let status: String
      let message: String?
    }
    let body: Body
    switch result {
    case .browser(let ticket):
      body = Body(kind: "return", attemptId: attemptID, proof: proof.value, ticket: ticket)
    case .sdk(let parameters):
      body = Body(kind: "sdk", attemptId: attemptID, proof: proof.value, query: parameters)
    }
    let result: Response = try await client.request(
      "/api/connector-oauth/complete", method: "POST", body: JSONEncoder().encode(body))
    guard result.status == "success" else {
      throw APIClientError.http(
        status: 400, message: result.message ?? "Authorization failed. Try again.")
    }
  }
  public func completeSession(slug: String, receipt: ChatConnectorReceipt, code: String?)
    async throws -> ChatConnectorReceipt
  {
    guard let id = receipt.sessionId, UUID(uuidString: id) != nil, let token = receipt.sessionToken
    else { throw APIClientError.invalidResponse }
    var body = ["sessionToken": token]
    body["code"] = code
    let data = try JSONEncoder().encode(body)
    if code == nil {
      return try await client.request(
        "/api/connectors/\(slug)/oauth/device/sessions/\(id)/poll", method: "POST", body: data)
    }
    return try await client.request(
      "/api/connectors/\(slug)/external-code/sessions/\(id)/complete", method: "POST", body: data)
  }
}

import Foundation

public enum SetupSubscription: String, CaseIterable, Sendable {
  case codex = "Codex"
  case claude = "Claude Code"
  case google = "Google AI"

  var accountType: PersonalSubscriptions.SubscriptionsElement.TypeValue {
    switch self {
    case .codex: .codexOauthToken
    case .claude: .claudeCodeOauthToken
    case .google: .antigravity
    }
  }

  fileprivate var routes: (start: ApiRoute, complete: ApiRoute, cancel: ApiRoute, host: String) {
    switch self {
    case .codex:
      (ApiRoutes.codexSignIn, ApiRoutes.codexComplete, ApiRoutes.codexCancel, "auth.openai.com")
    case .claude:
      (ApiRoutes.claudeSignIn, ApiRoutes.claudeComplete, ApiRoutes.claudeCancel, "claude.com")
    case .google:
      (
        ApiRoutes.antigravitySignIn, ApiRoutes.antigravityComplete, ApiRoutes.antigravityCancel,
        "accounts.google.com"
      )
    }
  }
}

public struct SetupSignIn: Sendable {
  public let provider: SetupSubscription
  public let verificationCode: String?
  let url: URL
  let expires: ContinuousClock.Instant
  let interval: Duration?
  fileprivate let token: String
}

struct DesktopOnboardingClient: Sendable {
  let api: APIClient
  let token: @Sendable (Bool) async throws -> String

  private func request(_ route: ApiRoute, _ body: JSONValue? = nil) async throws -> APIResponse {
    try Task.checkCancellation()
    let response = try await api.authenticatedRequest(
      route, body: body, timeout: 30, tokenProvider: token)
    try Task.checkCancellation()
    guard response.status == 200 || response.status == 201 else {
      if let problem = try? response.decode(ApiError.self) {
        throw DesktopFailure(problem.error.code, problem.error.message)
      }
      throw DesktopFailure("setup_failed", String(localized: "Couldn’t reach Okou. Try again."))
    }
    return response
  }

  func subscriptions() async throws -> [PersonalSubscriptions.SubscriptionsElement] {
    try await request(ApiRoutes.personalSubscriptions).decode(PersonalSubscriptions.self)
      .subscriptions.filter { $0.isActive != false }
  }

  func start(_ provider: SetupSubscription, reconnect: String?) async throws -> SetupSignIn {
    var body: JSONValue = .object(["mode": .string(reconnect == nil ? "add" : "reconnect")])
    if let reconnect { body["modelProviderId"] = .string(reconnect) }
    if provider != .google { body["scope"] = .string("personal") }
    let response = try await request(provider.routes.start, body)
    let token: String
    let address: String
    let seconds: Int
    var code: String?
    var interval: Duration?
    switch provider {
    case .codex:
      let auth = try response.decode(CodexSignIn.self)
      (token, address, seconds) = (auth.sessionToken, auth.browserUrl, auth.expiresIn)
      code = auth.verificationCode
      interval = .seconds(max(1, auth.interval))
    case .claude:
      let auth = try response.decode(ClaudeSignIn.self)
      (token, address, seconds) = (auth.sessionToken, auth.browserUrl, auth.expiresIn)
    case .google:
      let auth = try response.decode(AntigravitySignIn.self)
      (token, address, seconds) = (auth.sessionToken, auth.browserUrl, auth.expiresIn)
    }
    guard let url = URL(string: address), url.scheme == "https", url.host == provider.routes.host,
      url.user == nil, url.password == nil, url.port == nil
    else { throw DesktopFailure("invalid_url", String(localized: "Invalid sign-in link.")) }
    return SetupSignIn(
      provider: provider, verificationCode: code, url: url, expires: .now + .seconds(seconds),
      interval: interval, token: token)
  }

  func complete(_ signIn: SetupSignIn, code: String? = nil) async throws -> Bool {
    var body: JSONValue = .object(["sessionToken": .string(signIn.token)])
    if let code { body["authorizationCode"] = .string(code) }
    let response = try await request(signIn.provider.routes.complete, body)
    switch response.body["status"].string {
    case "pending" where signIn.provider == .codex: return false
    case "complete": return true
    default:
      throw DesktopFailure(
        "unexpected_status", String(localized: "Couldn’t confirm the subscription."))
    }
  }

  func cancel(_ signIn: SetupSignIn) async throws {
    _ = try await request(
      signIn.provider.routes.cancel, .object(["sessionToken": .string(signIn.token)]))
  }

  func project(host: String, folder: URL, projectID: String, eventID: String) async throws -> String
  {
    let path = folder.path
    let projects = try await request(ApiRoutes.projects).decode(DesktopProjects.self)
    if let existing = projects.projects.first(where: {
      $0.connectionId == host && $0.path == path && $0.archived != true
    }) {
      return existing.id
    }
    let result = try await request(
      ApiRoutes.createProject,
      .object([
        "id": .string(projectID), "eventId": .string(eventID),
        "name": .string(folder.lastPathComponent), "path": .string(path),
        "connectionId": .string(host),
      ]))
    return try result.decode(CreatedProject.self).id
  }
}

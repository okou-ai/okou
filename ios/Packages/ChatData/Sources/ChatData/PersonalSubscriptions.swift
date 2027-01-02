import Foundation

public enum PersonalSubscriptionType: String, CaseIterable, Sendable, Identifiable {
  case codex = "codex-oauth-token"
  case claude = "claude-code-oauth-token"
  case antigravity = "antigravity"
  case grok
  public var id: String { rawValue }
  public var supportsDeviceAuth: Bool { self != .antigravity }
  public static func connectionOptions(for features: SidebarFeatureSwitches) -> [Self] {
    guard features.canLinkSubscriptions else { return [] }
    return allCases.filter {
      $0.supportsDeviceAuth && ($0 != .grok || features.isEnabled("_grokSubscription"))
    }
  }
}

public struct PersonalSubscription: Decodable, Identifiable, Sendable {
  public let id: String
  public let type: String
  public let isActive: Bool?
  public let accountEmail: String?
  public let accountLabel: String?
  public let workspaceName: String?
  public let planType: String?
  public let needsReconnect: Bool
  public let lastRefreshErrorCode: String?
  public let subscriptionUsage: Usage?
  public let subscriptionUsageBeforeReset: Usage?
  public let subscriptionUsageCachedAt: Date?
  public let subscriptionResetPeriod: String?
  public let subscriptionNextResetAt: Date?
  public let subscriptionResetSupported: Bool?
  public let subscriptionResetCredits: Int?
  public let subscriptionResetCreditsNextExpiresAt: Date?

  public struct Usage: Decodable, Sendable {
    public let fiveHour: Window?
    public let weekly: Window?
    public let monthly: Window?
    public let modelWindows: [ModelWindow]?
    public let observedAt: Date?
  }
  public struct Window: Decodable, Sendable {
    public let usedPercent: Double?
    public let remainingPercent: Double?
    public let resetAt: Date?
    public let windowSeconds: Double?
    public var remaining: Double? {
      let raw = remainingPercent ?? usedPercent.map { 100 - $0 }
      return raw.flatMap { $0.isFinite ? max(0, min(100, $0)) : nil }
    }
  }
  public struct ModelWindow: Decodable, Sendable {
    public let key: String
    public let label: String
    public let usedPercent: Double?
    public let remainingPercent: Double?
    public let resetAt: Date?
    public let windowSeconds: Double?
  }
  public enum UsageWindowKind: Equatable, Sendable {
    case fiveHour
    case weekly
    case monthly
    case model(String)
  }
  public struct UsageWindow: Identifiable, Sendable {
    public let id: String
    public let kind: UsageWindowKind
    public let window: Window
  }
  private var usageWindows: [UsageWindow] {
    let weekly = subscriptionUsage?.weekly
    var windows: [UsageWindow] = []
    if let fiveHour = subscriptionUsage?.fiveHour {
      windows.append(
        UsageWindow(
          id: "fiveHour",
          kind: .fiveHour,
          window: Window(
            usedPercent: fiveHour.usedPercent,
            remainingPercent: fiveHour.remainingPercent,
            resetAt: fiveHour.resetAt ?? weekly?.resetAt, windowSeconds: fiveHour.windowSeconds)))
    }
    if let weekly { windows.append(UsageWindow(id: "week", kind: .weekly, window: weekly)) }
    if let monthly = subscriptionUsage?.monthly {
      windows.append(UsageWindow(id: "month", kind: .monthly, window: monthly))
    }
    return windows
  }
  private var modelUsageWindows: [UsageWindow] {
    guard let rawWindows = subscriptionUsage?.modelWindows, !rawWindows.isEmpty else {
      return []
    }
    let weekly = subscriptionUsage?.weekly
    var seenKeys: Set<String> = []
    var windows: [UsageWindow] = []
    for model in rawWindows {
      let key = model.key.trimmingCharacters(in: .whitespacesAndNewlines)
      let label = model.label.trimmingCharacters(in: .whitespacesAndNewlines)
      guard !key.isEmpty, !label.isEmpty, seenKeys.insert(key).inserted else { continue }
      let window = Window(
        usedPercent: model.usedPercent,
        remainingPercent: model.remainingPercent,
        resetAt: model.resetAt ?? weekly?.resetAt,
        windowSeconds: model.windowSeconds)
      guard window.remaining != nil || window.resetAt != nil else { continue }
      windows.append(UsageWindow(id: "model:\(key)", kind: .model(label), window: window))
    }
    return windows
  }
  public var observedWindows: [UsageWindow] { usageWindows + modelUsageWindows }
  public var observedAt: Date? {
    subscriptionUsageCachedAt ?? subscriptionUsageBeforeReset?.observedAt
  }

  /// Re-evaluate a confirmed snapshot at the reset boundary, even before the next refresh.
  public func currentUsageWindows(at date: Date) -> [UsageWindow] {
    let live = observedWindows.filter { $0.window.resetAt.map { $0 > date } ?? true }
    guard live.contains(where: { $0.kind == .weekly && $0.window.remaining == 0 }) else {
      return live
    }
    return live.map { usage in
      switch usage.kind {
      case .weekly, .monthly: return usage
      case .fiveHour, .model:
        return UsageWindow(
          id: usage.id, kind: usage.kind,
          window: Window(
            usedPercent: 100, remainingPercent: 0, resetAt: usage.window.resetAt,
            windowSeconds: usage.window.windowSeconds))
      }
    }
  }
  public var limitingUsage: UsageWindow? {
    usageWindows.reduce(nil) { current, candidate in
      guard let remaining = candidate.window.remaining else { return current ?? candidate }
      guard let previous = current?.window.remaining else { return candidate }
      return remaining <= previous ? candidate : current
    }
  }
  public var limitingWindow: Window? { limitingUsage?.window }
}

/// Session tokens stay in the flow owner, never in persisted chat models or logs.
public struct SubscriptionAuthSession: Decodable, Sendable {
  public let sessionToken: String
  public let browserUrl: URL
  public let verificationCode: String?
  public let expiresIn: Int
  public let interval: Int?
}
public struct SubscriptionAuthCompletion: Decodable, Sendable {
  public let status: String
  public let errorMessage: String?
  public let interval: Int?
}

public struct PersonalSubscriptionService: Sendable {
  private let client: APIClient
  public init(client: APIClient) { self.client = client }
  public func list() async throws -> [PersonalSubscription] {
    struct Response: Decodable, Sendable { let modelProviders: [PersonalSubscription] }
    let response: Response = try await client.request("/api/me/model-providers")
    return response.modelProviders
  }
  public func activate(id: String) async throws {
    try await client.data(
      "/api/me/model-provider-accounts/\(id)/active", method: "PUT", body: Data("{}".utf8))
  }
  public func disconnect(id: String) async throws {
    try await client.data("/api/me/model-provider-accounts/\(id)", method: "DELETE")
  }
  public func reset(id: String, idempotencyKey: String) async throws -> String {
    struct Response: Decodable, Sendable { let outcome: String }
    let response: Response = try await client.request(
      "/api/me/model-provider-accounts/\(id)/subscription-reset",
      method: "POST", body: JSONEncoder().encode(["idempotencyKey": idempotencyKey]))
    return response.outcome
  }
  public func start(type: PersonalSubscriptionType, accountID: String?) async throws
    -> SubscriptionAuthSession
  {
    var body = ["scope": "personal", "mode": accountID == nil ? "add" : "reconnect"]
    body["modelProviderId"] = accountID
    let data = try JSONEncoder().encode(body)
    switch type {
    case .codex:
      return try await client.request(
        "/api/model-providers/codex/device-auth/sessions", method: "POST", body: data)
    case .grok:
      return try await client.request(
        "/api/model-providers/grok/device-auth/sessions", method: "POST", body: data)
    case .claude:
      return try await client.request(
        "/api/model-providers/claude-code/device-auth/sessions", method: "POST", body: data)
    case .antigravity:
      throw APIClientError.invalidResponse
    }
  }
  public func complete(type: PersonalSubscriptionType, token: String, code: String? = nil)
    async throws -> SubscriptionAuthCompletion
  {
    var body = ["sessionToken": token]
    if type == .claude { body["authorizationCode"] = code }
    let data = try JSONEncoder().encode(body)
    switch type {
    case .codex:
      return try await client.request(
        "/api/model-providers/codex/device-auth/sessions/complete", method: "POST", body: data)
    case .grok:
      return try await client.request(
        "/api/model-providers/grok/device-auth/sessions/complete", method: "POST", body: data)
    case .claude:
      return try await client.request(
        "/api/model-providers/claude-code/device-auth/sessions/complete",
        method: "POST", body: data)
    case .antigravity:
      throw APIClientError.invalidResponse
    }
  }
  public func cancel(type: PersonalSubscriptionType, token: String) async throws {
    let body = try JSONEncoder().encode(["sessionToken": token])
    switch type {
    case .codex:
      try await client.data(
        "/api/model-providers/codex/device-auth/sessions/cancel", method: "POST", body: body)
    case .grok:
      try await client.data(
        "/api/model-providers/grok/device-auth/sessions/cancel", method: "POST", body: body)
    case .claude:
      try await client.data(
        "/api/model-providers/claude-code/device-auth/sessions/cancel", method: "POST", body: body)
    case .antigravity:
      throw APIClientError.invalidResponse
    }
  }
}

import Foundation

public struct ChatBillingRecovery: Decodable, Equatable, Sendable {
  private let canBuyCredits: Bool
  private let credits: Double
  public let tier: String?
  public var hasCredits: Bool { canBuyCredits && credits > 0 }
  public var creditBalance: Double { credits }
  public var canUpgradePlan: Bool { tier != "limited-free-1" }
}

/// Identifies a workspace plan upgrade card link (`/?settings=billing&billingView=plans`).
public struct ChatPlanUpgradeAction: Hashable, Sendable {
  public let originalURL: URL

  public static func parse(_ value: String, webURL: URL) -> Self? {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
      let origin = URLComponents(url: webURL, resolvingAgainstBaseURL: false),
      ["http", "https"].contains(parts.scheme?.lowercased() ?? ""),
      parts.scheme?.lowercased() == origin.scheme?.lowercased(),
      parts.host?.lowercased() == origin.host?.lowercased(),
      (parts.port ?? (parts.scheme == "https" ? 443 : 80))
        == (origin.port ?? (origin.scheme == "https" ? 443 : 80)),
      parts.user == nil, parts.password == nil,
      parts.percentEncodedPath == "/" || parts.percentEncodedPath.isEmpty
    else { return nil }
    let items = parts.queryItems ?? []
    guard items.first(where: { $0.name == "settings" })?.value == "billing",
      items.first(where: { $0.name == "billingView" })?.value == "plans"
    else { return nil }
    return Self(originalURL: url)
  }
}

extension APIClient {
  public func billingStatus() async throws -> ChatBillingRecovery {
    try await request("/api/billing/status")
  }
}

extension ChatCommands {
  public func billingRecovery() async throws -> ChatBillingRecovery {
    try await client.billingStatus()
  }
}

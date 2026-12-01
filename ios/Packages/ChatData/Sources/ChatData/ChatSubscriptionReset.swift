import Foundation

/// A trusted subscription usage-reset card link (`/subscriptions/<uuid>/reset?idempotencyKey=<uuid>`).
public struct ChatSubscriptionResetAction: Hashable, Sendable {
  public let accountID: String
  public let idempotencyKey: String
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
      parts.user == nil, parts.password == nil
    else { return nil }
    let path = parts.percentEncodedPath.split(separator: "/", omittingEmptySubsequences: false)
    guard path.count == 4, path[1] == "subscriptions", path[3] == "reset",
      let account = UUID(uuidString: String(path[2]))
    else { return nil }
    let keys = (parts.queryItems ?? []).filter { $0.name == "idempotencyKey" }
    guard keys.count == 1, let key = keys.first?.value.flatMap(UUID.init(uuidString:)) else {
      return nil
    }
    return Self(
      accountID: account.uuidString.lowercased(),
      idempotencyKey: key.uuidString.lowercased(),
      originalURL: url)
  }
}

extension APIClient {
  public func personalSubscription(id: String) async throws -> PersonalSubscription? {
    do {
      let account: PersonalSubscription = try await request("/api/me/subscriptions/\(id)")
      guard account.id.lowercased() == id.lowercased() else { return nil }
      return account
    } catch let error as APIClientError where error.statusCode == 404 {
      return nil
    }
  }
}

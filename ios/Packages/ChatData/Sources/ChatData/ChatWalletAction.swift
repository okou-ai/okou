import ChatDomain
import Foundation

/// Link Wallet / Stripe hosted action link; the URL opens the provider and never proves approval.
public struct ChatWalletAction: Hashable, Sendable {
  public enum Kind: String, Hashable, Sendable {
    case connect, approve, `continue`
  }

  public let kind: Kind
  public let hostname: String
  public let oauthState: String?
  public let originalURL: URL

  public static func parse(_ value: String) -> Self? {
    guard let url = URL(string: value),
      let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
      parts.scheme?.lowercased() == "https",
      parts.user == nil, parts.password == nil, parts.port == nil,
      let host = parts.host?.lowercased()
    else { return nil }

    let path = parts.percentEncodedPath
    if host == "login.link.com", path == "/auth" {
      let scopes =
        parts.queryItems?.first(where: { $0.name == "scope" })?.value?
        .split(whereSeparator: \.isWhitespace).map(String.init) ?? []
      let supported: Set<String> = [
        "payment_methods.agentic", "userinfo:read", "financial_insights.transactions.read"
      ]
      guard scopes.contains(where: supported.contains) else { return nil }
      let rawState = parts.queryItems?.first(where: { $0.name == "state" })?.value
      let oauthState =
        rawState.flatMap { ($0.count >= 43 && $0.count <= 128) ? $0 : nil }
      return Self(kind: .connect, hostname: host, oauthState: oauthState, originalURL: url)
    }

    if host == "app.link.com" {
      let isApprove =
        path == "/approve" || path.hasPrefix("/approve/")
        || path == "/activity/approve" || path.hasPrefix("/activity/approve/")
      return Self(
        kind: isApprove ? .approve : .continue, hostname: host, oauthState: nil, originalURL: url)
    }

    if host == "hooks.stripe.com",
      path == "/redirect/authenticate" || path.hasPrefix("/redirect/authenticate/")
        || path == "/3d_secure_2/hosted" || path.hasPrefix("/3d_secure_2/hosted/")
    {
      return Self(kind: .continue, hostname: host, oauthState: nil, originalURL: url)
    }

    return nil
  }
}

public struct ChatWalletConnectStatus: Decodable, Equatable, Sendable {
  public enum Status: String, Decodable, Sendable {
    case pending, authorized, expired, failed, unavailable
  }

  public let status: Status
  public let authorizationId: String?

  public init(status: Status, authorizationId: String? = nil) {
    self.status = status
    self.authorizationId = authorizationId
  }
}

public struct ChatWalletSpendStatus: Decodable, Equatable, Sendable {
  public enum Status: String, Decodable, Sendable {
    case pending, approved, continued, stopped, unavailable
  }

  public let status: Status

  public init(status: Status) {
    self.status = status
  }
}

extension APIClient {
  public func walletConnectStatus(state: String) async throws -> ChatWalletConnectStatus {
    do {
      let body = try JSONEncoder().encode(["state": state])
      return try await request("/api/wallet/connect/status", method: "POST", body: body)
    } catch let error as APIClientError where error.statusCode == 403 {
      return ChatWalletConnectStatus(status: .unavailable)
    }
  }

  public func walletSpendStatus(threadID: String, approvalURL: URL) async throws
    -> ChatWalletSpendStatus
  {
    do {
      let body = try JSONEncoder().encode([
        "threadId": threadID, "approvalUrl": approvalURL.absoluteString
      ])
      return try await request("/api/wallet/spend/status", method: "POST", body: body)
    } catch let error as APIClientError where error.statusCode == 403 {
      return ChatWalletSpendStatus(status: .unavailable)
    }
  }
}

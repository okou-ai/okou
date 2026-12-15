import ChatDomain
import Foundation

/// A trusted banking access request link (`/banking/access?reason=...&threadId=...&callbackPrompt=...`).
public struct ChatBankingAction: Hashable, Sendable {
  public let reason: String
  public let threadID: String
  public let callbackPrompt: String
  public let originalURL: URL

  public static func parse(_ value: String, webURL: URL, threadID: String) -> Self? {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
      let origin = URLComponents(url: webURL, resolvingAgainstBaseURL: false),
      ["http", "https"].contains(parts.scheme?.lowercased() ?? ""),
      parts.scheme?.lowercased() == origin.scheme?.lowercased(),
      parts.host?.lowercased() == origin.host?.lowercased(),
      (parts.port ?? (parts.scheme == "https" ? 443 : 80))
        == (origin.port ?? (origin.scheme == "https" ? 443 : 80)),
      parts.user == nil, parts.password == nil,
      parts.percentEncodedPath == "/banking/access",
      let expectedThread = UUID(uuidString: threadID)
    else { return nil }
    let items = parts.percentEncodedQueryItems ?? []
    let reason = formDecodedValue(items, names: ["reason"])
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let queryThread = formDecodedValue(items, names: ["threadId", "chatThreadId"])
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let callbackPrompt = formDecodedValue(items, names: ["callbackPrompt"])
      .trimmingCharacters(in: .whitespacesAndNewlines)
    guard !reason.isEmpty, reason.count <= 500, !callbackPrompt.isEmpty,
      let parsedThread = UUID(uuidString: queryThread),
      parsedThread.uuidString.lowercased() == expectedThread.uuidString.lowercased()
    else { return nil }
    return Self(
      reason: reason, threadID: expectedThread.uuidString.lowercased(),
      callbackPrompt: callbackPrompt, originalURL: url)
  }

  private static func formDecodedValue(_ items: [URLQueryItem], names: [String]) -> String {
    guard let raw = items.first(where: { names.contains($0.name) })?.value else { return "" }
    return raw.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? raw
  }
}

public enum ChatBankingGrantDuration: String, CaseIterable, Codable, Sendable, Identifiable {
  case oneHour = "1h"
  case twentyFourHours = "24h"
  case sevenDays = "7d"
  case thirtyDays = "30d"
  public var id: String { rawValue }
}

public struct ChatBankingWorkspaceStatus: Decodable, Equatable, Sendable {
  public struct Account: Decodable, Equatable, Sendable, Identifiable {
    public let id: String
    public let name: String?
    public let institutionName: String?
    public let type: String?
    public let last4: String?
    public let repairRequired: Bool
  }

  public struct RepairInstitution: Decodable, Equatable, Sendable, Identifiable {
    public let institutionLoginId: String
    public let institutionName: String?
    public var id: String { institutionLoginId }
  }

  public struct Connection: Decodable, Equatable, Sendable {
    public let id: String
    public let status: String
    public let accounts: [Account]
    public let repairInstitutions: [RepairInstitution]
  }

  public struct Session: Decodable, Equatable, Sendable {
    public let id: String
    public let mode: String
    public let status: String
    public let institutionLoginId: String?
  }

  public struct Grant: Decodable, Equatable, Sendable {
    public let status: String
    public let accountIds: [String]
    public let purpose: String?
    public let expiresAt: Date?
  }

  public let connection: Connection?
  public let session: Session?
  public let grant: Grant?

  public var healthyAccounts: [Account] {
    connection?.accounts.filter { !$0.repairRequired } ?? []
  }

  public var activeGrant: Grant? {
    grant?.status == "active" ? grant : nil
  }
}

public struct ChatBankingConnectSession: Decodable, Equatable, Sendable {
  public let sessionId: String
  public let url: URL
}

extension APIClient {
  public func bankingAccessStatus() async throws -> ChatBankingWorkspaceStatus {
    try await request("/api/banking/access-requests/current")
  }

  public func createBankingConnectSession(mode: String, institutionLoginId: String? = nil)
    async throws -> ChatBankingConnectSession
  {
    struct Payload: Encodable {
      let mode: String
      let institutionLoginId: String?
    }
    let body = try JSONEncoder().encode(
      Payload(mode: mode, institutionLoginId: institutionLoginId))
    return try await request(
      "/api/banking/workspace/connect-sessions", method: "POST", body: body)
  }

  public func saveBankingGrant(
    accountIDs: [String], duration: ChatBankingGrantDuration, purpose: String
  ) async throws -> ChatBankingWorkspaceStatus {
    struct Payload: Encodable {
      let accountIds: [String]
      let duration: String
      let purpose: String
    }
    let body = try JSONEncoder().encode(
      Payload(accountIds: accountIDs, duration: duration.rawValue, purpose: purpose))
    try await reverify()
    return try await request("/api/banking/workspace/grant", method: "POST", body: body)
  }

  public func revokeBankingGrant() async throws -> ChatBankingWorkspaceStatus {
    try await request("/api/banking/workspace/grant/revoke", method: "POST", body: Data("{}".utf8))
  }
}

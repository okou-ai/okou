import ChatDomain
import Foundation

/// A portable access link, bound to the conversation that presents it.
public struct ChatComputerAuthorizationAction: Hashable, Sendable {
  public let identifier: String
  public let originalURL: URL
  public let threadID: String
  public let callbackPrompt: String?
  public let isValid: Bool

  /// Historical requests in transcripts must not open in the browser as ordinary links.
  public static func isRetiredLink(_ url: URL, webURL: URL) -> Bool {
    url.path.hasPrefix("/computer-use/shell/authorize/")
      && ChatPermissionAction.trustedPlatformURL(url.absoluteString, webURL: webURL) != nil
  }

  public static func parse(_ value: String, webURL: URL, threadID: String) -> Self? {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
      let origin = URLComponents(url: webURL, resolvingAgainstBaseURL: false),
      ["https", "http"].contains(parts.scheme?.lowercased() ?? ""),
      parts.scheme?.lowercased() == origin.scheme?.lowercased(),
      parts.host?.lowercased() == origin.host?.lowercased(),
      (parts.port ?? (parts.scheme == "https" ? 443 : 80))
        == (origin.port ?? (origin.scheme == "https" ? 443 : 80)),
      parts.user == nil, parts.password == nil
    else { return nil }
    let path = parts.path.split(separator: "/", omittingEmptySubsequences: false)
    guard path.count == 4, path[1] == "browser", path[2] == "authorize" else { return nil }
    let identifier = String(path[3])
    var decoded = parts
    decoded.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(
      of: "+", with: "%20")
    let query = decoded.queryItems ?? []
    let prompt = query.first { $0.name == "callbackPrompt" }?.value
    let callbackThread = query.first { $0.name == "threadId" }?.value
    let validCallback =
      (!query.contains { $0.name == "callbackPrompt" || $0.name == "threadId" })
      || (prompt?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false
        && callbackThread?.lowercased() == threadID.lowercased())
    let validIdentifier =
      identifier.range(of: "^[A-Za-z0-9_-]+$", options: .regularExpression) != nil
    return Self(
      identifier: identifier, originalURL: url, threadID: threadID,
      callbackPrompt: prompt,
      isValid: validIdentifier && validCallback && parts.fragment == nil
        && UUID(uuidString: threadID) != nil && Set(query.map(\.name)).count == query.count)
  }
}

/// Cloud Browser authorization for one conversation.
public struct ChatComputerAuthorizationRequest: Equatable, Sendable {
  public enum Status: Sendable { case pending, approved, expired }

  public let id: String
  public let status: Status
  public let expiresAt: Date

  public func effectiveStatus(at date: Date) -> Status {
    expiresAt <= date ? .expired : status
  }
}

private struct BrowserAuthorizationResponse: Decodable, Sendable {
  let id: String
  let chatThreadId: String
  let expiresAt: Date
  let completedAt: Date?
  let cloudBrowserEnabled: Bool
}

extension APIClient {
  public func computerAuthorization(_ action: ChatComputerAuthorizationAction) async throws
    -> ChatComputerAuthorizationRequest
  {
    guard action.isValid else { throw APIClientError.invalidURL }
    let result: BrowserAuthorizationResponse = try await request(
      "/api/browser/authorization-requests/\(action.identifier)")
    guard result.chatThreadId.lowercased() == action.threadID.lowercased(),
      UUID(uuidString: result.id) != nil
    else { throw ChatError.invalidContract("This authorization belongs to a different chat.") }
    return ChatComputerAuthorizationRequest(
      id: result.id, status: result.completedAt == nil ? .pending : .approved,
      expiresAt: result.expiresAt)
  }

  public func applyComputerAuthorization(_ action: ChatComputerAuthorizationAction) async throws {
    guard action.isValid else { throw APIClientError.invalidURL }
    try await data(
      "/api/browser/authorization-requests/\(action.identifier)/apply", method: "POST",
      body: Data("{}".utf8))
  }
}

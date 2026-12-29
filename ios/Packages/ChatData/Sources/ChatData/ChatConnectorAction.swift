import Foundation

public struct ChatConnectorTarget: Codable, Equatable, Sendable {
  public let kind: String
  public let connectorSlug: String?
  public let customConnectorId: String?
  public var query: [URLQueryItem] {
    [URLQueryItem(name: "kind", value: kind)]
      + (connectorSlug.map { [URLQueryItem(name: "connectorSlug", value: $0)] } ?? [])
      + (customConnectorId.map { [URLQueryItem(name: "customConnectorId", value: $0)] } ?? [])
  }
  public static func builtin(_ slug: String) -> Self {
    Self(kind: "builtin", connectorSlug: slug, customConnectorId: nil)
  }
  public static func custom(_ id: String) -> Self {
    Self(kind: "custom", connectorSlug: nil, customConnectorId: id.lowercased())
  }
}

/// A trusted action reference is still subject to current server ownership and authorization.
public struct ChatConnectorAction: Equatable, Sendable, Identifiable {
  public enum Kind: Equatable, Sendable {
    case connect(slug: String)
    case reconnect(target: ChatConnectorTarget, connectionID: String)
    case memberApproval(target: ChatConnectorTarget, connectionID: String, requestID: String)
    case configuration(target: ChatConnectorTarget, connectionID: String?)
    case unavailable
  }
  public let id: String
  public let kind: Kind

  public let threadID: String?
  public let callbackPrompt: String?

  public var isMemberApproval: Bool {
    if case .memberApproval = kind { return true }
    return false
  }

  public static func configuration(
    target: ChatConnectorTarget, threadID: String?, connectionID: String? = nil
  ) -> Self {
    Self(
      id: UUID().uuidString, kind: .configuration(target: target, connectionID: connectionID),
      threadID: threadID, callbackPrompt: nil)
  }

  public func confirming(accountID: String?) -> Self {
    guard case .configuration(let target, _) = kind, let accountID else { return self }
    return Self(
      id: id, kind: .configuration(target: target, connectionID: accountID),
      threadID: threadID, callbackPrompt: nil)
  }
}

/// A browser confirmation already has an attempt. It must not start a native connection.
public enum ChatConnectorLink: Equatable, Sendable {
  case confirmation(URL, attemptID: String)
  case action(ChatConnectorAction)

  public static func parse(_ value: String, webURL: URL, threadID: String)
    -> Self?
  {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      url.scheme?.lowercased() == webURL.scheme?.lowercased(),
      url.host?.lowercased() == webURL.host?.lowercased(), url.port == webURL.port,
      url.user == nil, url.password == nil,
      var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
    else { return nil }
    let path = components.path.split(separator: "/", omittingEmptySubsequences: false)
    let connectorPath =
      path.count >= 4 && path[1] == "connectors"
      && ["connect", "authorize", "reconnect"].contains(String(path[3]))
    let accountPath =
      path.count == 5 && path[1] == "connectors"
      && path[2] == "accounts" && (path[4] == "select" || path[4] == "member-approval")
    let confirmation = components.percentEncodedPath == "/connectors/oauth/confirm"
    guard confirmation || connectorPath || accountPath else { return nil }
    // Match URLSearchParams form decoding without changing percent-encoded literal plus signs.
    components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(
      of: "+", with: "%20")
    let query = components.queryItems ?? []
    func param(_ key: String) -> String? { query.first { $0.name == key }?.value }
    func invalid() -> Self {
      .action(.init(id: value, kind: .unavailable, threadID: threadID, callbackPrompt: nil))
    }
    guard Set(query.map(\.name)).count == query.count,
      UUID(uuidString: threadID) != nil
    else { return invalid() }
    if confirmation {
      guard components.fragment == nil, query.count == 1,
        let attempt = param("attemptId"), validAttemptID(attempt)
      else { return invalid() }
      return .confirmation(url, attemptID: attempt)
    }
    let prompt = param("callbackPrompt")
    let callbackThread = param("threadId")
    guard
      callbackThread == nil || callbackThread?.lowercased() == threadID.lowercased(),
      prompt == nil
        || (prompt?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false
          && callbackThread != nil)
    else { return invalid() }
    let kind: ChatConnectorAction.Kind
    if connectorPath {
      let slug = String(path[2]).lowercased()
      let builtin = slug.range(of: "^[a-z0-9][a-z0-9-]*$", options: .regularExpression) != nil
      let custom =
        slug.range(of: "^_[a-z0-9][a-z0-9-]{0,60}[a-z0-9]$", options: .regularExpression) != nil
      if path[3] == "reconnect" {
        guard path.count == 5, let id = UUID(uuidString: String(path[4])) else { return invalid() }
        let target: ChatConnectorTarget
        if builtin {
          target = .builtin(slug)
        } else if callbackThread != nil, slug.hasPrefix("custom:"),
          let customID = UUID(uuidString: String(slug.dropFirst("custom:".count)))
        {
          target = .custom(customID.uuidString)
        } else {
          return invalid()
        }
        kind = .reconnect(target: target, connectionID: id.uuidString.lowercased())
      } else {
        guard path.count == 4, builtin || (custom && path[3] == "connect") else { return invalid() }
        kind = .connect(slug: slug)
      }
    } else {
      guard path[4] == "member-approval", prompt != nil, callbackThread != nil,
        UUID(uuidString: String(path[3])) != nil,
        let requestID = param("requestId").flatMap(UUID.init(uuidString:))
      else { return invalid() }
      let target: ChatConnectorTarget
      if param("kind") == "builtin", let slug = param("connectorSlug"),
        slug.range(of: "^[a-z0-9][a-z0-9-]*$", options: .regularExpression) != nil,
        param("customConnectorId") == nil
      {
        target = .builtin(slug)
      } else if param("kind") == "custom", let id = param("customConnectorId"),
        UUID(uuidString: id) != nil, param("connectorSlug") == nil
      {
        target = .custom(id)
      } else {
        return invalid()
      }
      kind = .memberApproval(
        target: target, connectionID: String(path[3]).lowercased(),
        requestID: requestID.uuidString.lowercased())
    }
    return .action(.init(id: value, kind: kind, threadID: threadID, callbackPrompt: prompt))
  }

  private static func validAttemptID(_ value: String) -> Bool {
    if value == "00000000-0000-0000-0000-000000000000"
      || value == "ffffffff-ffff-ffff-ffff-ffffffffffff"
    {
      return true
    }
    guard let id = UUID(uuidString: value) else { return false }
    return (1...8).contains(id.uuid.6 >> 4) && (id.uuid.8 >> 6) == 2
  }
}

import ChatDomain
import Foundation

/// Identifies a Cloud Browser live session link (`/browsers/<threadId>`) on the platform origin.
public struct ChatBrowserSessionAction: Hashable, Sendable {
  public let threadID: String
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
    let trimmedPath = parts.percentEncodedPath.trimmingCharacters(
      in: CharacterSet(charactersIn: "/"))
    let segments = trimmedPath.split(separator: "/")
    guard segments.count == 2, segments[0] == "browsers",
      let id = UUID(uuidString: String(segments[1]))
    else { return nil }
    return Self(threadID: id.uuidString.lowercased(), originalURL: url)
  }
}

public struct ChatBrowserSession: Decodable, Equatable, Sendable {
  public enum Status: String, Decodable, Sendable {
    case active, suspended
  }

  public let threadId: String
  public let name: String
  public let status: Status
  public let viewerUrl: URL
  public let liveUrl: URL?
  public let screenshotUrl: URL?
  public let timeoutMinutes: Int
  public let idleExpiresAt: Date?
  public let suspendedAt: Date?
  public let suspensionReason: String?
}

public enum ChatBrowserSessionLookup: Equatable, Sendable {
  case session(ChatBrowserSession)
  case unauthorized
  case missing
}

private struct BrowserSessionEnvelope: Decodable, Sendable {
  let browser: ChatBrowserSession
}

extension APIClient {
  public func browserSession(threadID: String) async throws -> ChatBrowserSessionLookup {
    do {
      let envelope: BrowserSessionEnvelope = try await request(
        "/api/chat-threads/\(threadID)/browser")
      return .session(envelope.browser)
    } catch let error as APIClientError {
      if error.statusCode == 404 { return .missing }
      if error.statusCode == 403 && error.serverCode == "BROWSER_AUTHORIZATION_REQUIRED" {
        return .unauthorized
      }
      throw error
    }
  }

  public func openBrowserSession(threadID: String) async throws -> ChatBrowserSessionLookup {
    do {
      let envelope: BrowserSessionEnvelope = try await request(
        "/api/chat-threads/\(threadID)/browser/open", method: "POST", body: Data("{}".utf8))
      return .session(envelope.browser)
    } catch let error as APIClientError {
      if error.statusCode == 404 { return .missing }
      if error.statusCode == 403 && error.serverCode == "BROWSER_AUTHORIZATION_REQUIRED" {
        return .unauthorized
      }
      throw error
    }
  }

  public func leaseBrowserSession(threadID: String) async throws -> ChatBrowserSessionLookup {
    do {
      let envelope: BrowserSessionEnvelope = try await request(
        "/api/chat-threads/\(threadID)/browser/lease", method: "POST", body: Data("{}".utf8))
      return .session(envelope.browser)
    } catch let error as APIClientError {
      if error.statusCode == 404 { return .missing }
      if error.statusCode == 403 && error.serverCode == "BROWSER_AUTHORIZATION_REQUIRED" {
        return .unauthorized
      }
      throw error
    }
  }
}

import Foundation

/// An opaque approval request on the configured origin.
public struct ChatActionLink: Sendable {
  public let id: UUID
  public let url: URL

  public init?(_ value: String, webURL: URL) {
    let isRelative = value.hasPrefix("/actions/")
    guard isRelative || value.hasPrefix("http://") || value.hasPrefix("https://"),
      let parsed = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let parts = URLComponents(url: parsed, resolvingAgainstBaseURL: false),
      let origin = URLComponents(url: webURL, resolvingAgainstBaseURL: false),
      parts.scheme?.lowercased() == origin.scheme?.lowercased(),
      parts.host?.lowercased() == origin.host?.lowercased(),
      (parts.port ?? (parts.scheme?.lowercased() == "https" ? 443 : 80))
        == (origin.port ?? (origin.scheme?.lowercased() == "https" ? 443 : 80)),
      parts.user == nil, parts.password == nil,
      parts.percentEncodedPath.hasPrefix("/actions/")
    else { return nil }
    let rawID = String(parts.percentEncodedPath.dropFirst("/actions/".count))
    guard !rawID.contains("/"),
      rawID == rawID.lowercased(),
      let id = UUID(uuidString: rawID),
      (1...8).contains(id.uuid.6 >> 4),
      id.uuid.8 & 0xc0 == 0x80,
      let canonicalURL = URL(string: "/actions/" + id.uuidString.lowercased(), relativeTo: webURL)?
        .absoluteURL
    else { return nil }
    self.id = id
    self.url = canonicalURL
  }
}

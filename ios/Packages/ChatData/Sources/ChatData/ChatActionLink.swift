import Foundation

/// Only a canonical, opaque request on the configured origin is actionable.
public struct ChatActionLink: Sendable {
  public let id: UUID
  public let url: URL

  public init?(_ value: String, webURL: URL) {
    guard let rawID = value.split(separator: "/").last,
      let id = UUID(uuidString: String(rawID)),
      (1...8).contains(id.uuid.6 >> 4),
      id.uuid.8 & 0xc0 == 0x80
    else { return nil }
    let path = "/actions/" + id.uuidString.lowercased()
    guard let url = URL(string: path, relativeTo: webURL)?.absoluteURL,
      value == path || value == url.absoluteString
    else { return nil }
    self.id = id
    self.url = url
  }
}

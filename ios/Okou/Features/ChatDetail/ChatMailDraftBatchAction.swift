import Foundation

/// A review link naming a stored mail draft batch. The batch, not the link, owns its title and
/// members; the link is neither a mail entity nor an authorization grant.
struct ChatMailDraftBatchAction: Hashable, Sendable {
  let batchID: String
  let url: URL

  init?(value: String, webURL: URL) {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let components = URLComponents(url: url, resolvingAgainstBaseURL: true),
      ["http", "https"].contains(url.scheme?.lowercased() ?? ""),
      url.scheme?.lowercased() == webURL.scheme?.lowercased(),
      url.host()?.lowercased() == webURL.host()?.lowercased(),
      Self.port(url) == Self.port(webURL), components.user == nil, components.password == nil,
      components.percentEncodedPath == "/mail/drafts/batch",
      components.percentEncodedFragment?.isEmpty ?? true,
      let query = components.queryItems, query.count == 1, query[0].name == "batch",
      let batchID = query[0].value?.lowercased(), Self.isUUID(batchID)
    else { return nil }
    self.batchID = batchID
    self.url = url
  }

  // The API's UUID contract: RFC 9562 versions 1-8, plus the nil and max UUIDs.
  private static func isUUID(_ value: String) -> Bool {
    value.wholeMatch(
      of: #/[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#) != nil
      || value == "00000000-0000-0000-0000-000000000000"
      || value == "ffffffff-ffff-ffff-ffff-ffffffffffff"
  }

  private static func port(_ url: URL) -> Int {
    url.port ?? (url.scheme?.lowercased() == "https" ? 443 : 80)
  }
}

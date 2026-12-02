import Foundation

/// A portable review group, not a mail entity or authorization grant.
struct ChatMailDraftBatchAction: Hashable, Sendable {
  struct Identity: Hashable, Sendable {
    let ids: [String]
    let title: String
  }

  let ids: [String]
  let title: String
  let url: URL
  var identity: Identity { Identity(ids: ids, title: title) }

  init?(value: String, webURL: URL) {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      let components = URLComponents(url: url, resolvingAgainstBaseURL: true),
      ["http", "https"].contains(url.scheme?.lowercased() ?? ""),
      url.scheme?.lowercased() == webURL.scheme?.lowercased(),
      url.host()?.lowercased() == webURL.host()?.lowercased(),
      Self.port(url) == Self.port(webURL), components.user == nil, components.password == nil,
      components.fragment == nil, components.percentEncodedPath == "/mail/drafts/batch"
    else { return nil }
    var queryComponents = components
    // URLSearchParams encodes spaces as '+', unlike Foundation's queryItems decoder.
    queryComponents.percentEncodedQuery = components.percentEncodedQuery?
      .replacingOccurrences(of: "+", with: "%20")
    let query = queryComponents.queryItems ?? []
    let memberships = query.filter { $0.name == "ids" }
    let titles = query.filter { $0.name == "title" }
    guard memberships.count == 1, titles.count <= 1, let membership = memberships[0].value
    else { return nil }
    let inputs = membership.split(separator: ",", omittingEmptySubsequences: false)
    guard (1...20).contains(inputs.count) else { return nil }
    var ids: [String] = []
    var seen = Set<String>()
    for input in inputs {
      let id = input.lowercased()
      let standard =
        id.wholeMatch(
          of: #/[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}/#) != nil
      guard
        standard || id == "00000000-0000-0000-0000-000000000000"
          || id == "ffffffff-ffff-ffff-ffff-ffffffffffff"
      else { return nil }
      if seen.insert(id).inserted { ids.append(id) }
    }
    let title: String
    if let item = titles.first {
      guard let value = item.value else { return nil }
      title = value.trimmingCharacters(in: Self.titleWhitespace)
    } else {
      title = "Batch email"
    }
    // Match the producer's JavaScript string limit (UTF-16), including non-BMP titles.
    guard !title.isEmpty, title.utf16.count <= 120 else { return nil }
    self.ids = ids
    self.title = title
    self.url = url
  }

  // ECMAScript String.trim(), matching the shared URL producer rather than Foundation's set.
  private static let titleWhitespace = CharacterSet(
    charactersIn: "\u{0009}\u{000A}\u{000B}\u{000C}\u{000D}\u{0020}\u{00A0}\u{1680}"
      + "\u{2000}\u{2001}\u{2002}\u{2003}\u{2004}\u{2005}\u{2006}\u{2007}\u{2008}\u{2009}\u{200A}"
      + "\u{2028}\u{2029}\u{202F}\u{205F}\u{3000}\u{FEFF}")

  private static func port(_ url: URL) -> Int {
    url.port ?? (url.scheme?.lowercased() == "https" ? 443 : 80)
  }
}

import ChatDomain
import Foundation

/// Mirrors PWA artifact recognition. A recognized identity still needs authorization when resolved.
public enum ChatArtifactReference {
  public static func parse(_ value: String, webURL: URL, apiURL: URL) -> ChatArtifact? {
    guard !value.contains(where: \.isWhitespace), !value.hasPrefix("//"),
      let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      ["https", "http"].contains(url.scheme ?? ""), url.user == nil, url.password == nil
    else { return nil }
    let path = url.path(percentEncoded: true)
    if sameOrigin(url, webURL), url.query == nil,
      let match = path.wholeMatch(
        of: #/\/artifacts\/([a-f0-9]{32}|[a-z0-9]{10})(\.[a-z0-9]{1,12})?/#)
    {
      let hash = String(match.1)
      if hash.count == 32 && hash != String(repeating: "0", count: 32)
        && hash != String(repeating: "f", count: 32)
      {
        let chars = Array(hash)
        let id = [0..<8, 8..<12, 12..<16, 16..<20, 20..<32]
          .map { String(chars[$0]) }.joined(separator: "-")
        guard let uuid = UUID(uuidString: id), uuid.uuidString.lowercased() == id,
          ["1", "2", "3", "4", "5", "6", "7", "8"].contains(String(chars[12])),
          ["8", "9", "a", "b"].contains(String(chars[16]))
        else { return nil }
      }
      let reference = hash + (match.2.map(String.init) ?? "")
      return ChatArtifact(
        source: .reference(reference, fragment: url.fragment ?? ""), filename: reference)
    }
    if path == "/api/web/file-url", sameOrigin(url, apiURL) || sameOrigin(url, webURL),
      let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
      let id = components.queryItems?.first(where: { $0.name == "file_id" })?.value, !id.isEmpty
    {
      return ChatArtifact(
        source: .file(id),
        filename: components.queryItems?.first(where: { $0.name == "filename" })?.value ?? "File")
    }
    let legacy = path.wholeMatch(of: #/\/(?:f|artifacts)\/[^/]+\/[^/]+\/[^/]+/#) != nil
    let short = path.wholeMatch(of: #/\/artifacts\/[0-9a-z]{10}\.[^/]+/#) != nil
    let shortOrigin = ["https://a.okou.io:443", "https://files.sites.vm7.io:443"].contains(
      origin(url))
    let publication =
      path.wholeMatch(of: #/\/[0-9a-z]{10}\.[^/]+/#) != nil
      || path.wholeMatch(of: #/\/[a-f0-9]{24}\.[a-z0-9]{1,12}/#) != nil
    let trusted =
      platformOrigins(webURL, apiURL).contains(origin(url))
      || ["cdn.vm0.io", "cdn.okou.io", "cdn.vm7.io", "app.okou.ai"].contains(url.host ?? "")
      || isPreviewPlatform(url.host ?? "")
    let explicitOrigin = value.contains("://")
    if (legacy && (!explicitOrigin || trusted)) || (short && trusted && explicitOrigin)
      || (shortOrigin && publication)
    {
      guard let published = legacy ? normalizedLegacyURL(url, webURL: webURL) : url else {
        return nil
      }
      return ChatArtifact(source: .published(published), filename: url.lastPathComponent)
    }
    if ChatOfficialArtifactPreviews.websites.contains(url.absoluteString) {
      return ChatArtifact(
        source: .publishedSite(url), filename: url.host ?? "Web page", contentType: "text/html")
    }
    if ChatOfficialArtifactPreviews.urls.contains(url.absoluteString) {
      return ChatArtifact(source: .published(url), filename: url.lastPathComponent)
    }
    if let source = hostedSiteSource(url, webURL: webURL) {
      return ChatArtifact(
        source: source, filename: url.host ?? "Web page", contentType: "text/html")
    }
    return nil
  }

  /// An image can name its own app link as its cover. Use the already authorized
  /// content URL in that case, even when the app link and Web deployment use different hosts.
  static func isImageSelfReference(
    _ url: URL, artifact: ChatArtifact, webURL: URL, appLinkHost: String?
  ) -> Bool {
    guard case .reference(let reference, _) = artifact.source, artifact.kind == .image,
      url.user == nil, url.password == nil, url.query == nil,
      url.path(percentEncoded: true) == "/artifacts/\(reference)"
    else { return false }
    if sameOrigin(url, webURL) { return true }
    guard let appLinkHost else { return false }
    return origin(url) == "https://\(appLinkHost):443"
  }

  /// Only use the same policy-checked delivery routes as the Web client. Presigned
  /// storage URLs must retain their exact path encoding, query and signature.
  static func galleryImageURL(
    _ url: URL, contentType: String?, webURL: URL, size: ChatArtifacts.ThumbnailSize
  ) -> URL {
    guard size != .standard, url.scheme == "https", url.user == nil, url.password == nil,
      url.port == nil || url.port == 443, let host = url.host?.lowercased(),
      var parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
      !parts.percentEncodedPath.hasPrefix("/cdn-cgi/image/")
    else { return url }
    let type = contentType?.split(separator: ";").first?.trimmingCharacters(in: .whitespaces)
      .lowercased()
    let supported = [
      "image/avif", "image/gif", "image/heic", "image/jpeg", "image/png",
      "image/svg+xml", "image/webp"
    ]
    if let type, !type.isEmpty, type != "application/octet-stream" {
      guard supported.contains(type) else { return url }
    } else if !["avif", "gif", "heic", "jpeg", "jpg", "png", "svg", "webp"].contains(
      url.pathExtension.lowercased())
    {
      return url
    }
    // A long document needs a width-only rendition to keep its top crop legible.
    var dimensions = ["width=\(size.maximumWidth ?? 1080)"]
    if size.maximumPixelSize <= 2048 { dimensions.append("height=\(size.maximumPixelSize)") }
    let delivery = ["a.okou.io", "files.sites.vm7.io"].contains(host)
    if delivery,
      parts.percentEncodedPath.wholeMatch(
        of: #/\/(?:[a-z0-9]{10}|[a-f0-9]{24})\.[a-z0-9]{1,12}/#) != nil
    {
      guard parts.queryItems?.contains(where: { $0.name == "thumbnail" }) != true else {
        return url
      }
      let options = "thumbnail=1&\(dimensions.joined(separator: "&"))&fit=scale-down&quality=85"
      parts.percentEncodedQuery = [parts.percentEncodedQuery, options].compactMap { $0 }
        .joined(separator: "&")
      return parts.url ?? url
    }
    let transform =
      "/cdn-cgi/image/\(dimensions.joined(separator: ",")),fit=scale-down,format=auto,quality=85,metadata=none"
    if host.hasSuffix(".r2.cloudflarestorage.com"),
      parts.queryItems?.contains(where: { $0.name == "X-Amz-Signature" }) == true
    {
      let origin = isProduction(webURL) ? "https://a.okou.io" : "https://cdn.vm7.io"
      return URL(string: origin + transform + "/" + url.absoluteString) ?? url
    }
    guard
      delivery
        || ["cdn.vm0.io", "cdn.okou.io", "cdn.vm7.io", "static.vm0.io", "static.okou.io"]
          .contains(host)
    else { return url }
    parts.percentEncodedPath = transform + parts.percentEncodedPath
    return parts.url ?? url
  }

  private static func normalizedLegacyURL(_ url: URL, webURL: URL) -> URL? {
    let segments = url.path(percentEncoded: true).split(separator: "/").map(String.init)
    let user = segments[1]
    let storageUser =
      user == "user" || user.hasPrefix("user_") || user.hasPrefix("user-") ? user : "user_" + user
    guard webURL.host != nil else { return nil }
    let production = isProduction(webURL)
    var components = URLComponents()
    components.scheme = "https"
    components.host = production ? "cdn.vm0.io" : "cdn.vm7.io"
    components.percentEncodedPath =
      "/artifacts/\(segments[0] == "f" ? storageUser : user)/\(segments[2])/\(segments[3])"
    components.fragment = url.fragment
    return components.url
  }

  private static func sameOrigin(_ lhs: URL, _ rhs: URL) -> Bool { origin(lhs) == origin(rhs) }

  private static func origin(_ url: URL) -> String {
    let port = url.port ?? (url.scheme == "https" ? 443 : 80)
    return "\(url.scheme ?? "")://\(url.host?.lowercased() ?? ""):\(port)"
  }

  private static func isPreviewPlatform(_ host: String) -> Bool {
    host.hasSuffix(".vm7.ai")
      && host.range(of: #"(^|-)(platform|app|www|api)\."#, options: .regularExpression) != nil
  }

  private static func isProduction(_ url: URL) -> Bool {
    guard let host = url.host else { return false }
    return host == "okou.ai" || host.hasSuffix(".okou.ai")
  }

  private static func platformOrigins(_ webURL: URL, _ apiURL: URL) -> Set<String> {
    var origins: Set<String> = []
    for base in [webURL, apiURL] {
      origins.insert(origin(base))
      for service in ["api", "www", "app", "platform"] {
        var components = URLComponents(url: base, resolvingAgainstBaseURL: false)
        components?.host = base.host?.replacingOccurrences(
          of: #"(^|-)(platform|app|www|api)\."#,
          with: "$1" + service + ".", options: .regularExpression)
        if let url = components?.url { origins.insert(origin(url)) }
      }
    }
    return origins
  }

  private static func hostedSiteSource(_ url: URL, webURL: URL) -> ChatArtifact.Source? {
    guard let host = url.host, host != "files.sites.vm7.io" else { return nil }
    let domains = isProduction(webURL) ? ["okou.app", "sites.vm0.io"] : ["sites.vm7.io"]
    guard let domain = domains.first(where: { host.hasSuffix("." + $0) }) else { return nil }
    let slug = String(host.dropLast(domain.count + 1))
    guard slug.wholeMatch(of: #/[a-z0-9](?:[a-z0-9-]*[a-z0-9])?/#) != nil else { return nil }
    if ["pv-", "ps-", "sh-"].contains(where: slug.hasPrefix) {
      return .published(url)
    }
    return domain == "sites.vm0.io" ? .publishedSite(url) : .hostedSite(url)
  }
}

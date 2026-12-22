import Foundation

public enum ServiceOrigin {
  /// Mirrors the canonical platform-service-origin contract in packages/core.
  public static func api(for origin: URL) -> URL {
    var components = URLComponents(url: origin, resolvingAgainstBaseURL: false)!
    let host = components.host ?? ""
    if host == "okou.ai" || host.hasSuffix(".okou.ai") {
      components.host = "api.okou.ai"
    } else if let preview = host.wholeMatch(
      of: #/(staging|pr-[1-9][0-9]*)-app(?:\.omby\.ai|-okou-app-preview\.vm0\.workers\.dev)/#)
    {
      components.host = "okou-api-preview-\(preview.1).vm0.workers.dev"
    } else {
      var labels = host.split(separator: ".").map(String.init)
      if labels.count >= 3 {
        let index = labels.count - 3
        for service in ["platform", "app", "www", "api"] {
          if labels[index] == service {
            labels[index] = "api"
            break
          }
          if labels[index].hasSuffix("-" + service) {
            labels[index] = String(labels[index].dropLast(service.count)) + "api"
            break
          }
        }
        components.host = labels.joined(separator: ".")
      }
    }
    components.path = ""
    components.query = nil
    components.fragment = nil
    return components.url!
  }

  /// Never install a global header or a shared cookie for preview QA.
  static func authorizePreview(_ request: inout URLRequest, apiURL: URL, credential: String?) {
    guard let credential, !credential.isEmpty,
      let url = request.url, url.scheme == "https", apiURL.scheme == url.scheme,
      apiURL.port == nil, url.port == nil, let host = url.host, host == apiURL.host,
      host.wholeMatch(of: #/okou-api-preview-(staging|pr-[1-9][0-9]*)\.vm0\.workers\.dev/#) != nil,
      url.path.hasPrefix("/api/")
    else { return }
    request.setValue(credential, forHTTPHeaderField: previewHeader)
  }

  static let previewHeader = "x-vercel-protection-bypass"
}

#if DEBUG || STAGING
  import Foundation

  /// A runtime-only QA credential, scoped to the API host instead of every request.
  enum StagingPreviewAccess {
    static func configure(
      apiURL: URL, bypass: String?, storage: HTTPCookieStorage = .shared
    ) {
      guard apiURL.scheme == "https", let host = apiURL.host,
        host == "okou-api-preview-staging.vm0.workers.dev"
          || host.wholeMatch(of: #/okou-api-preview-pr-[1-9][0-9]*\.vm0\.workers\.dev/#) != nil,
        let bypass, !bypass.isEmpty,
        let cookie = HTTPCookie(properties: [
          .name: "x-vercel-protection-bypass", .value: bypass,
          .originURL: apiURL,
          .path: apiURL.appendingPathComponent("api").path,
          .secure: "TRUE",
          .expires: Date().addingTimeInterval(3600)
        ])
      else { return }
      storage.setCookie(cookie)
    }
  }
#endif

#if DEBUG || STAGING
  import Foundation

  /// A runtime-only QA credential, scoped to the API host instead of every request.
  enum StagingPreviewAccess {
    static func configure(
      apiURL: URL, bypass: String?, storage: HTTPCookieStorage = .shared
    ) {
      guard apiURL.scheme == "https", apiURL.port == nil, apiURL.user == nil,
        apiURL.password == nil, let host = apiURL.host,
        host.wholeMatch(of: #/(staging|pr-[1-9][0-9]{0,42})-api\.omby\.ai/#) != nil
          || host.wholeMatch(
            of: #/okou-api-preview-(staging|pr-[1-9][0-9]{0,42})\.vm0\.workers\.dev/#) != nil,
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

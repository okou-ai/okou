#if DEBUG || STAGING
  import Foundation
  import XCTest

  @testable import Okou

  final class StagingPreviewAccessTests: XCTestCase {
    func testPreviewOverridesSelectOneAppAndAPIPair() throws {
      let configuration = try AppConfiguration(environment: ["OKOU_PREVIEW_PR_NUMBER": "59648"])
      XCTAssertEqual(configuration.apiURL.absoluteString, "https://pr-59648-api.omby.ai")
      XCTAssertEqual(configuration.webURL.absoluteString, "https://pr-59648-app.omby.ai")
      for invalid in ["0", "01", "1.other", "staging", String(repeating: "1", count: 44)] {
        XCTAssertThrowsError(try AppConfiguration(environment: ["OKOU_PREVIEW_PR_NUMBER": invalid]))
      }
    }

    func testPreviewCredentialStaysOnOneSecureAPIHost() throws {
      for host in [
        "pr-59648-api.omby.ai", "staging-api.omby.ai",
        "okou-api-preview-pr-59648.vm0.workers.dev", "okou-api-preview-staging.vm0.workers.dev"
      ] {
        let storage = try XCTUnwrap(URLSessionConfiguration.ephemeral.httpCookieStorage)
        let origin = try XCTUnwrap(URL(string: "https://\(host)"))
        StagingPreviewAccess.configure(apiURL: origin, bypass: "fixture", storage: storage)
        let cookies = try XCTUnwrap(
          storage.cookies(for: origin.appendingPathComponent("api/auth/me")))
        XCTAssertEqual(cookies.map(\.name), ["x-vercel-protection-bypass"])
        XCTAssertEqual(cookies.map(\.value), ["fixture"])
        XCTAssertEqual(cookies.map(\.domain), [host])
        XCTAssertEqual(cookies.map(\.path), ["/api"])
        XCTAssertTrue(cookies.allSatisfy(\.isSecure))
        for other in [
          "https://pr-7-api.omby.ai/api/auth/me", "https://pr-59648-app.omby.ai/api/auth/me",
          "https://api.okou.ai/api/auth/me"
        ] {
          let target = try XCTUnwrap(URL(string: other))
          XCTAssertTrue((storage.cookies(for: target) ?? []).isEmpty)
        }
      }
    }

    func testUntrustedOriginsCannotInstallAPreviewCookie() throws {
      let storage = try XCTUnwrap(URLSessionConfiguration.ephemeral.httpCookieStorage)
      for value in [
        "https://pr-0-api.omby.ai", "https://pr-01-api.omby.ai", "https://api.okou.ai",
        "https://staging-api.omby.ai.example.org", "https://pr-1-api.omby.ai:8443",
        "http://pr-1-api.omby.ai", "https://user@pr-1-api.omby.ai"
      ] {
        let url = try XCTUnwrap(URL(string: value))
        StagingPreviewAccess.configure(apiURL: url, bypass: "fixture", storage: storage)
      }
      XCTAssertTrue((storage.cookies ?? []).isEmpty)
    }
  }
#endif

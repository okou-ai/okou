import Foundation
import XCTest

@testable import Okou

final class StagingPreviewAccessTests: XCTestCase {
  func testPreviewAccessCookieOnlyReachesTheStagingAPI() throws {
    let storage = try XCTUnwrap(URLSessionConfiguration.ephemeral.httpCookieStorage)
    let api = try XCTUnwrap(URL(string: "https://okou-api-preview-staging.vm0.workers.dev"))
    StagingPreviewAccess.configure(apiURL: api, bypass: "qa-fixture", storage: storage)
    let isolated = try XCTUnwrap(URLSessionConfiguration.ephemeral.httpCookieStorage)
    let endpoint = api.appendingPathComponent("api/projects")
    XCTAssertTrue(isolated.cookies(for: endpoint)?.isEmpty ?? true)
    let headers = HTTPCookie.requestHeaderFields(with: storage.cookies(for: endpoint) ?? [])
    XCTAssertEqual(headers["Cookie"], "x-vercel-protection-bypass=qa-fixture")

    for origin in [
      "https://informed-calf-6.clerk.accounts.dev/api/projects",
      "https://storage.example.invalid/api/projects",
      "https://okou-api-preview-pr-42.vm0.workers.dev/api/projects",
      "https://api.okou.ai/api/projects",
      "http://okou-api-preview-staging.vm0.workers.dev/api/projects",
      "https://okou-api-preview-staging.vm0.workers.dev/unrelated"
    ] {
      let url = try XCTUnwrap(URL(string: origin))
      XCTAssertTrue(storage.cookies(for: url)?.isEmpty ?? true, origin)
    }

    StagingPreviewAccess.configure(
      apiURL: try XCTUnwrap(URL(string: "https://api.okou.ai")),
      bypass: "qa-fixture", storage: storage)
    XCTAssertTrue(
      storage.cookies(for: try XCTUnwrap(URL(string: "https://api.okou.ai/api/projects")))?
        .isEmpty ?? true)
  }
}

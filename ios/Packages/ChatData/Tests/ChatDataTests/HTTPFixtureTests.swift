import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

final class HTTPFixtureTests: XCTestCase {
  func testUnhandledAndMiscredentialedRequestsFailBeforeTheRouteCanRecordAnEffect() async throws {
    let failures = Mutex<[String]>([])
    let writes = Mutex(0)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { message in failures.withLock { $0.append(message) } },
      handler: ChatHTTPFixture.scopedAPI(version: "1.2.3") { request in
        guard request.url?.path != "/missing" else { throw URLError(.unsupportedURL) }
        writes.withLock { $0 += 1 }
        return ChatHTTPResponse(body: "{}")
      })
    for path in ["missing", "api/indicators", "transfer"] {
      let url = fixture.baseURL.appending(path: path)
      var request = URLRequest(url: url)
      if path == "transfer" {
        request.setValue("Bearer local-test-session", forHTTPHeaderField: "Authorization")
      }
      do {
        _ = try await fixture.session.data(for: request)
        XCTFail("An unowned request cannot be delivered")
      } catch let error as URLError { XCTAssertEqual(error.code, .unsupportedURL) }
      XCTAssertTrue(failures.withLock { $0.contains { $0.contains("GET " + url.absoluteString) } })
    }
    XCTAssertEqual(writes.withLock { $0 }, 0)
  }
}

import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

final class HTTPFixtureTests: XCTestCase {
  func testAnUnhandledRouteIsReportedEvenWhenTheCallerCatchesItsTransportError() async throws {
    let failures = Mutex<[String]>([])
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { value in
        failures.withLock { $0.append(value) }
      },
      handler: { _ in
        throw URLError(.unsupportedURL)
      })
    do {
      _ = try await fixture.session.data(from: fixture.baseURL.appending(path: "missing"))
      XCTFail("An unregistered route must fail")
    } catch let error as URLError { XCTAssertEqual(error.code, .unsupportedURL) }
    XCTAssertTrue(failures.withLock { $0.contains { $0.contains("/missing") } })
  }
}

import ChatDataTestSupport
import Foundation
import XCTest

func canonicalRequests() throws -> [[String: Any]] {
  let resource = try XCTUnwrap(
    Bundle.module.url(forResource: "FixtureRouteRequests", withExtension: "json"))
  let examples = try XCTUnwrap(
    JSONSerialization.jsonObject(with: Data(contentsOf: resource)) as? [[String: Any]])
  XCTAssertFalse(examples.isEmpty)
  return examples
}

final class RegisteredFixtureRouteTests: XCTestCase {
  /// The TypeScript contracts suite validates these same examples against the original input schemas.
  func testEveryRegisteredOperationAcceptsItsCanonicalRequestAndRejectsWrongMethodsAndQueries()
    throws
  {
    for row in try canonicalRequests() {
      let method = try XCTUnwrap(row["method"] as? String)
      let route = try XCTUnwrap(row["route"] as? String)
      let target = row["target"] as? String ?? route
      var parts = try XCTUnwrap(URLComponents(string: "https://example.invalid" + target))
      var request = URLRequest(url: try XCTUnwrap(parts.url))
      request.httpMethod = method
      if let binary = row["bodyBase64"] as? String {
        request.httpBody = try XCTUnwrap(Data(base64Encoded: binary))
        request.setValue(
          try XCTUnwrap(row["contentType"] as? String), forHTTPHeaderField: "Content-Type")
      } else if let body = row["body"] {
        request.httpBody = try JSONSerialization.data(
          withJSONObject: body, options: .fragmentsAllowed)
      }
      XCTAssertNoThrow(try validatedFixtureAPIRequest(request), "\(method) \(target)")
      try checkBodyCases(row["bodyCases"] as? [[String: Any]] ?? [], request: request)
      var wrongMethod = request
      wrongMethod.httpMethod = "TRACE"
      XCTAssertThrowsError(try validatedFixtureAPIRequest(wrongMethod), "\(method) \(target)")
      let unknown = URLQueryItem(name: "unexpectedFixtureField", value: "1")
      // Provider callbacks deliberately accept arbitrary provider fields. Duplicate keys remain invalid.
      parts.queryItems =
        (parts.queryItems ?? [])
        + (route == "/api/connectors/:connectorSlug/callback" ? [unknown, unknown] : [unknown])
      request.url = try XCTUnwrap(parts.url)
      XCTAssertThrowsError(try validatedFixtureAPIRequest(request), "\(method) \(target)")
    }
  }
  private func checkBodyCases(_ cases: [[String: Any]], request: URLRequest) throws {
    for sample in cases {
      let name = try XCTUnwrap(sample["name"] as? String)
      let accepted = try XCTUnwrap(sample["valid"] as? Bool)
      var candidate = request
      candidate.httpBody = try JSONSerialization.data(withJSONObject: try XCTUnwrap(sample["body"]))
      if accepted {
        XCTAssertNoThrow(try validatedFixtureAPIRequest(candidate), name)
      } else {
        XCTAssertThrowsError(try validatedFixtureAPIRequest(candidate), name)
      }
    }
  }
}

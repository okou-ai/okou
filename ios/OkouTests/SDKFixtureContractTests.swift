import Foundation
import Synchronization
import XCTest

@MainActor
final class SDKFixtureContractTests: XCTestCase {
  func testIdentityRoutesValidateOwnershipAndPaginationBeforeObservers() async throws {
    let reports = Mutex<[String]>([])
    let seen = Mutex(0)
    let fixture = try AuthenticationHTTPFixture(onUnhandledRequest: { message in
      reports.withLock { $0.append(message) }
    })
    addTeardownBlock { await fixture.close() }
    fixture.state.withLock { $0.workspaceIDs = ["org_one", "org_two"] }
    fixture.identityOverride.withLock { hook in
      hook = { _ in
        seen.withLock { $0 += 1 }
        return nil
      }
    }
    let id = fixture.state.withLock { $0.sessionID }
    let session = "/v1/client/sessions/" + id
    let paged = "/v1/me/organization_memberships"
    func request(_ verb: String, _ path: String, _ form: String? = nil) -> URLRequest {
      var result = URLRequest(url: URL(string: "http://127.0.0.1" + path)!)
      result.httpMethod = verb
      result.httpBody = form.map { Data($0.utf8) }
      return result
    }
    let invalid = [
      request("POST", "/v1/client"), request("GET", "/v1/client/sign_ins"),
      request("POST", "/v1/client/sessions/other/tokens"),
      request("POST", "/v1/client/sessions/other/remove"), request("GET", session + "/tokens"),
      request("GET", paged + "?offset=-1&limit=1"), request("GET", paged + "?offset=0&limit=0"),
      request("GET", paged + "?offset=0&offset=1&limit=1"), request("GET", paged + "?limit=1"),
      request("POST", session + "/touch", "intent=select_org&active_organization_id=foreign"),
      request("POST", session + "/touch", "active_organization_id=org_two"),
      request("POST", "/v1/organizations", "name=")
    ]
    for input in invalid {
      do {
        _ = try await fixture.response(input)
        XCTFail("Unexpected response to \(input.httpMethod!) \(input.url!)")
      } catch let error as URLError { XCTAssertEqual(error.code, .unsupportedURL) }
    }
    XCTAssertEqual(reports.withLock { $0.count }, invalid.count)
    XCTAssertEqual(seen.withLock { $0 }, 0)
    let reads = await fixture.memberships.count()
    let touches = await fixture.activation.count()
    XCTAssertEqual(reads, 0)
    XCTAssertEqual(touches, 0)
    XCTAssertFalse(fixture.state.withLock { $0.signedOut })
    XCTAssertEqual(fixture.state.withLock { $0.activeWorkspaceID }, "org_one")

    let result = try await fixture.response(request("GET", paged + "?offset=1&limit=1"))
    XCTAssertTrue(result.body.contains("org_two"))
    XCTAssertFalse(result.body.contains("org_one"))
    _ = try await fixture.response(
      request("POST", session + "/touch", "intent=select_org&active_organization_id=org_two"))
    XCTAssertEqual(fixture.state.withLock { $0.activeWorkspaceID }, "org_two")
    XCTAssertEqual(seen.withLock { $0 }, 2)
    let issued = try await fixture.response(request("POST", session + "/tokens"))
    struct Token: Decodable { let jwt: String }
    let token = try JSONDecoder().decode(Token.self, from: Data(issued.body.utf8))
    XCTAssertTrue(fixture.recognizes("Bearer " + token.jwt))
    XCTAssertFalse(fixture.recognizes("Bearer unrelated"))
    fixture.replaceAccount()
    let revoked = try await fixture.response(request("POST", session + "/tokens"))
    XCTAssertEqual(revoked.status, 401)
    XCTAssertThrowsError(try JSONDecoder().decode(Token.self, from: Data(revoked.body.utf8)))
    XCTAssertEqual(seen.withLock { $0 }, 3)
  }

  func testOnlyACompleteUpgradeToTheSDKRouteCanAdmitARealtimeConnection() throws {
    let key = Data(0..<16).base64EncodedString()
    let request = [
      "GET /?format=json HTTP/1.1", "Host: 127.0.0.1", "Upgrade: websocket",
      "Connection: keep-alive, Upgrade", "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + key,
      "", ""
    ].joined(separator: "\r\n")
    XCTAssertEqual(RealtimeHTTPFixture.webSocketKey(in: request), key)
    for (before, after) in [
      ("GET /?", "POST /?"), ("GET /?", "PUT /?"), ("GET /?", "GET /other?"),
      ("Upgrade: websocket", "Upgrade: http"), ("keep-alive, Upgrade", "keep-alive"),
      ("Version: 13", "Version: 12"), (key, "c2hvcnQ="),
      ("Sec-WebSocket-Key: " + key, "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Key: " + key)
    ] {
      XCTAssertNil(
        RealtimeHTTPFixture.webSocketKey(in: request.replacingOccurrences(of: before, with: after)))
    }
  }
}

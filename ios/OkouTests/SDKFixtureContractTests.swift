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

  func testOnlyTheAuthenticatedSDKRouteCanOpenARealtimeSocket() throws {
    let server = RealtimeSocketFixture(
      clientID: "user", workspaceID: "org",
      onSubscriptions: { XCTFail("Unexpected subscription") },
      onPresenceEnter: { XCTFail("Unexpected presence") })
    defer { server.stop() }
    let peer = RecordingPeer()
    let route =
      "wss://realtime.invalid:443/?clientId=user&accessToken=fixture.jwt.token&format=json"
    for (method, url) in [
      ("POST", route), ("PUT", route),
      ("GET", route.replacingOccurrences(of: "/?", with: "/other?")),
      ("GET", route.replacingOccurrences(of: "wss:", with: "ws:")),
      ("GET", route.replacingOccurrences(of: "realtime.invalid", with: "other.invalid")),
      ("GET", route.replacingOccurrences(of: "clientId=user", with: "clientId=other")),
      ("GET", route.replacingOccurrences(of: "fixture.jwt.token", with: "wrong")),
      ("GET", route.replacingOccurrences(of: "format=json", with: "format=msgpack")),
      ("GET", route + "&accessToken=fixture.jwt.token")
    ] {
      var request = URLRequest(url: try XCTUnwrap(URL(string: url)))
      request.httpMethod = method
      XCTAssertThrowsError(try server.open(peer, request: request))
    }
    XCTAssertTrue(peer.messages.withLock { $0.isEmpty })
    try server.open(peer, request: URLRequest(url: try XCTUnwrap(URL(string: route))))
    let payload = try XCTUnwrap(peer.messages.withLock { $0.first })
    let connected = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
    XCTAssertEqual(connected["action"] as? Int, 4)
    XCTAssertEqual(
      (connected["connectionDetails"] as? [String: Any])?["clientId"] as? String, "user")
  }

  func testSubscriptionsRequireBothOwnedChannelsOnTheSameSocket() throws {
    let ready = Mutex(0)
    let server = RealtimeSocketFixture(
      clientID: "user", workspaceID: "org",
      onSubscriptions: { ready.withLock { $0 += 1 } },
      onPresenceEnter: { XCTFail("Unexpected presence") })
    defer { server.stop() }
    let request = URLRequest(
      url: try XCTUnwrap(
        URL(
          string:
            "wss://realtime.invalid:443/?clientId=user&accessToken=fixture.jwt.token&format=json")))
    let old = RecordingPeer()
    let current = RecordingPeer()
    func attach(_ channel: String, on peer: RecordingPeer) throws {
      let data = try JSONSerialization.data(withJSONObject: ["action": 10, "channel": channel])
      try server.receive(data, from: peer)
    }
    try server.open(old, request: request)
    try attach("user-org:user:org", on: old)
    try server.open(current, request: request)
    try attach("user-org:user:org:member", on: current)
    try attach("user-org:user:org:member", on: current)
    try attach("user-org-foreground:user:org", on: current)
    try attach("user-org:user:org", on: old)
    server.close(old)
    XCTAssertThrowsError(try attach("user-org:user:other", on: current))
    XCTAssertThrowsError(try server.attached("user-org:user:org"))
    XCTAssertEqual(ready.withLock { $0 }, 0)
    try attach("user-org:user:org", on: current)
    try server.attached("user-org:user:org")
    XCTAssertEqual(ready.withLock { $0 }, 1)
    let payload = try XCTUnwrap(current.messages.withLock { $0.last })
    let reply = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
    XCTAssertEqual(reply["action"] as? Int, 11)
    XCTAssertEqual(reply["channel"] as? String, "user-org:user:org")
  }
}

private final class RecordingPeer: RealtimeSocketPeer {
  let messages = Mutex<[Data]>([])
  func deliver(_ data: Data) { messages.withLock { $0.append(data) } }
  func goAway() { XCTFail("Unexpected disconnect") }
}

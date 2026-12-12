import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@MainActor
final class ChatSharingTests: XCTestCase {
  func testSharedSelectionCanBeRestrictedAndReadBackUsingTheLastKnownRevision() async throws {
    let id = UUID().uuidString.lowercased()
    let path = "/api/shared-threads/\(id)/visibility"
    let selection = [eventIdentity(2), eventIdentity(5)]
    let requests = Mutex<[String]>([])
    let stored = Mutex(["id": id, "audience": "organization"])
    let http = ChatHTTPFixture.api { request in
      let verb = try XCTUnwrap(request.httpMethod)
      requests.withLock { $0.append(verb) }
      let payload = chatRequestBody(request)
      switch (verb, request.url?.path) {
      case ("POST", "/api/chat-threads/\(fixtureThread)/shared-threads/visibility"):
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
        XCTAssertEqual(body["id"] as? String, id)
        XCTAssertEqual(body["eventIds"] as? [String], selection)
        XCTAssertEqual(body["audience"] as? String, "organization")
        return try ChatHTTPResponse(status: 201, json: ["id": id])
      case ("PUT", path):
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with: payload) as? [String: Any])
        let audience = try XCTUnwrap(body["audience"] as? String)
        stored.withLock { state in
          if let revision = state["revision"] {
            XCTAssertEqual(body["expectedRevision"] as? String, revision)
          } else {
            XCTAssertTrue(body["expectedRevision"] is NSNull)
          }
          state["audience"] = audience
          state["revision"] = UUID().uuidString
        }
      case ("GET", path): XCTAssertTrue(payload.isEmpty)
      default: throw URLError(.unsupportedURL)
      }
      return try ChatHTTPResponse(json: stored.withLock { $0 })
    }
    let client = http.client
    let link = try await client.shareThread(
      threadID: fixtureThread, eventIDs: selection, audience: .organization, id: id)
    XCTAssertEqual(link, id)
    var revision: String?
    for audience in [ChatShareAudience.private, .organization] {
      let receipt = try await client.changeChatShareVisibility(
        id: link, audience: audience, revision: revision)
      let visible = try await client.chatShareVisibility(id: link)
      XCTAssertEqual(receipt.id, link)
      XCTAssertEqual(receipt.audience, audience)
      XCTAssertEqual(visible.id, link)
      XCTAssertEqual(visible.audience, audience)
      XCTAssertNotEqual(receipt.revision, revision)
      revision = try XCTUnwrap(receipt.revision)
      XCTAssertEqual(visible.revision, revision)
    }
    XCTAssertEqual(requests.withLock { $0 }, ["POST", "PUT", "GET", "PUT", "GET"])
  }
}

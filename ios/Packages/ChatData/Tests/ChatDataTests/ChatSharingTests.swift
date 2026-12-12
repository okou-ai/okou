import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatSharingTests: XCTestCase {
  func testSharingUsesTheExistingWebVisibilityContract() async throws {
    let shareID = UUID().uuidString
    let requests = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture.api { request in
      let response: ChatHTTPResponse
      switch (request.httpMethod, request.url?.path) {
      case ("POST", "/api/chat-threads/\(fixtureThread)/shared-threads/visibility"):
        response = ChatHTTPResponse(status: 201, body: #"{"id":"\#(shareID)"}"#)
      case ("PUT", "/api/shared-threads/\(shareID)/visibility"):
        response = ChatHTTPResponse(
          body: #"{"id":"\#(shareID)","audience":"organization","revision":null}"#)
      default:
        throw URLError(.unsupportedURL)
      }
      requests.withLock { $0.append(request) }
      return response
    }
    let id = try await fixture.client.shareThread(
      threadID: fixtureThread, eventIDs: [eventIdentity(1)], audience: .organization, id: shareID)
    let visibility = try await fixture.client.changeChatShareVisibility(
      id: id, audience: .organization, revision: nil)
    XCTAssertEqual(visibility.audience, .organization)
    let writes = requests.withLock { $0.filter { $0.httpMethod != "GET" } }
    let creation = try XCTUnwrap(writes.first)
    XCTAssertEqual(
      creation.url?.path, "/api/chat-threads/\(fixtureThread)/shared-threads/visibility")
    let creationBody = try XCTUnwrap(
      JSONSerialization.jsonObject(with: chatRequestBody(creation)) as? [String: Any])
    XCTAssertEqual(creationBody["eventIds"] as? [String], [eventIdentity(1)])
    XCTAssertEqual(creationBody["id"] as? String, shareID)
    let update = try XCTUnwrap(writes.last)
    let updateBody = try XCTUnwrap(
      JSONSerialization.jsonObject(with: chatRequestBody(update)) as? [String: Any])
    XCTAssertTrue(updateBody["expectedRevision"] is NSNull)
  }
}

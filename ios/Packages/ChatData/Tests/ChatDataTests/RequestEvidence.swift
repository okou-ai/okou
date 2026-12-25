import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

extension URLRequest {
  func require(_ method: String, _ path: String, query: [String: String] = [:]) throws {
    guard matchesChatRequest(self, method: method, path: path, query: query) else {
      throw URLError(.unsupportedURL)
    }
  }

  func fields() throws -> MessageJSON {
    try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(self))
  }
}

/// Capture bytes at the network boundary, including attempts that lose the response.
final class RequestEvidence: Sendable {
  private let requests = Mutex<[URLRequest]>([])
  var all: [URLRequest] { requests.withLock { $0 } }
  func server(_ respond: @escaping ChatHTTPFixture.Handler) -> ChatHTTPFixture {
    ChatHTTPFixture.api { [self] request in
      requests.withLock { $0.append(request) }
      return try await respond(request)
    }
  }
  func single(file: StaticString = #filePath, line: UInt = #line) throws -> URLRequest {
    let snapshot = all
    XCTAssertEqual(snapshot.count, 1, file: file, line: line)
    return try XCTUnwrap(snapshot.first, file: file, line: line)
  }
}

let rowPath = "/api/chat-threads/\(fixtureThread)/event-rows"
let snapshotPath = "/api/chat-threads/\(fixtureThread)/event-snapshot"
let listPath = "/api/chat-threads/events"

func conversationLog(_ request: URLRequest, rows: [String]) throws -> ChatHTTPResponse {
  if request.url?.path == snapshotPath {
    try request.require("GET", snapshotPath)
    return .init(status: 404, errorCode: "CHAT_EVENT_SNAPSHOT_NOT_FOUND", message: "No archive")
  }
  return try chatEventRowsResponse(request, threadID: fixtureThread, rows: rows)
}

extension MessageJSON {
  var elements: [MessageJSON]? {
    guard case .array(let values) = self else { return nil }
    return values
  }
}

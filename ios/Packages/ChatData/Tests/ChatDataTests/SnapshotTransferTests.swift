import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@MainActor
final class SnapshotTransferTests: XCTestCase {
  func testGzipListAndHistoryUseSignedTransportAndResumeOnAuthenticatedCursors() async throws {
    let thread = "30000000-0000-4000-8000-000000000001"
    let last = "30000000-0000-4000-8000-000000000004"
    let historyPath = "/api/chat-threads/\(thread)"
    let downloads = Mutex<[String]>([])
    let server = try ChatFileHTTPServer(paths: ["/list.gz", "/rows.gz"]) { request in
      XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
      XCTAssertFalse(
        (request.allHTTPHeaderFields ?? [:]).keys.contains {
          $0.lowercased().hasPrefix("x-client-")
        })
      XCTAssertTrue(request.value(forHTTPHeaderField: "Accept-Encoding")?.contains("gzip") == true)
      let path = request.url?.path ?? ""
      downloads.withLock { $0.append(path) }
      let list = path == "/list.gz"
      return .init(
        headers: [
          "Content-Encoding": "gzip",
          "Content-Type": list ? "application/json" : "application/x-ndjson"
        ], body: list ? listArchive : historyArchive)
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let api = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture.api(clientVersion: "4.5.6") { request in
      guard request.httpMethod == "GET", let path = request.url?.path else {
        throw URLError(.unsupportedURL)
      }
      let response: ChatHTTPResponse
      switch path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        response = ChatHTTPResponse(
          body: """
            {"url":"\(origin.appendingPathComponent("list.gz").absoluteString)","expiresInSeconds":60,"latestEventId":"\(last)","latestSeqId":2}
            """)
      case "/api/chat-threads/events":
        guard try listEventsCursor(request, path: path) == 2 else {
          throw URLError(.unsupportedURL)
        }
        response = try listEventsResponse(
          request, path: path,
          events: [
            #"{"id":"30000000-0000-4000-8000-000000000005","seqId":3,"kind":"renamed","chatThreadId":"\#(thread)","title":"Updated chat","selectedModel":null,"pinOrder":null,"createdAt":"2026-09-17T10:00:01.000Z"}"#
          ])
      case "/api/indicators" where request.url?.query == nil:
        response = ChatHTTPResponse(body: #"{"unreadAt":{},"threads":{"\#(thread)":"unread"}}"#)
      case historyPath + "/event-snapshot" where request.url?.query == nil:
        response = ChatHTTPResponse(
          body: """
            {"url":"\(origin.appendingPathComponent("rows.gz").absoluteString)","expiresInSeconds":60,"lastEventId":"\(last)","lastSeqId":2}
            """)
      case historyPath + "/event-rows":
        let cursor = try requireChatEventRowsRequest(request, threadID: thread) {
          $0 == 2 ? last : nil
        }
        guard cursor.after == 2 else { throw URLError(.unsupportedURL) }
        response = ChatHTTPResponse(
          body: #"{"rows":[],"cursor":{"lastEventId":"\#(last)","lastSeqId":2},"hasMore":false}"#)
      default: throw URLError(.unsupportedURL)
      }
      api.withLock { $0.append(request) }
      return response
    }
    let service = ChatSync(client: fixture.client)
    let list = try await service.threads()
    XCTAssertEqual(list.map(\.title), ["Updated chat"])
    XCTAssertEqual(list.first?.indicator, .unread)
    let history = try await service.eventHistory(threadID: thread)
    XCTAssertEqual(history.messages.map(\.text), ["Gzip history works."])
    XCTAssertEqual(history.messages.first?.role, .assistant)
    XCTAssertEqual(history.executionState, .completed)
    XCTAssertEqual(history.persistedEventIDs.count, 2)
    XCTAssertEqual(downloads.withLock { $0 }, ["/list.gz", "/rows.gz"])
    let requests = api.withLock { $0 }
    // The server can append a row while the archive is being transferred. A fresh
    // history confirms its tail once even when the first page reported no more rows.
    XCTAssertEqual(
      requests.compactMap { $0.url?.path },
      [
        "/api/chat-threads/snapshot", "/api/chat-threads/events", "/api/indicators",
        historyPath + "/event-snapshot", historyPath + "/event-rows", historyPath + "/event-rows"
      ])
    let session = try XCTUnwrap(requests.first?.value(forHTTPHeaderField: "X-Client-Session-Id"))
    XCTAssertNotNil(UUID(uuidString: session))
    XCTAssertEqual(session, session.lowercased())
    for request in requests {
      XCTAssertEqual(
        request.value(forHTTPHeaderField: "Authorization"), "Bearer local-test-session")
      XCTAssertEqual(request.value(forHTTPHeaderField: "X-Client-Type"), "iOS")
      XCTAssertEqual(request.value(forHTTPHeaderField: "X-Client-Version"), "4.5.6")
      XCTAssertEqual(request.value(forHTTPHeaderField: "X-Client-Session-Id"), session)
    }
    XCTAssertEqual(
      Set(requests.compactMap { $0.value(forHTTPHeaderField: "X-Client-Request-Id") }).count,
      requests.count)
  }
}
// Two history rows, gzip-compressed once with mtime=0.
private let historyArchive = Data(
  base64Encoded:
    "H4sIAAAAAAAC/91QsW7CMBDd+YrIM4mcgCiwMVQVCwuZurnJiUQktrHPgTTKv3MmrUBMESMn66Sz33v3/DpW5mzNZnyo8Nbmvi3/x7+asSnLCoFpYUDk25GsmFjGybHwxMOhUUewnw1I9DzpqopWK4lwwbTV8HR1x9CiG2sPJwcyg52rf8A8v97xFk5+iEmK/oSQb5BsJjxZhHwVxh9pzNfcn4isfZM18PzBAlMOtcOoBmvFAehRi7ZSgvS6wZn0Yl+/pQ6K0qIybXBW5mgj1veTbnTs87eNPXkpdpKLMlXrCoj4mLrX7idXS9t9i9ACAAA="
)!
// A compacted { chatThreads: [...] } archive with the same gzip metadata as R2.
private let listArchive = Data(
  base64Encoded:
    "H4sIAAAAAAAC/41RwU7DMAz9FZTzitJuDOgNpEnbAXFY4YI4hMRbI6VJ5bjjUPXfcbpVlBOzIkvPfi/PcXqha0VVjaBMFOVHL6wRpVjKc2RjWqX0MMFL5GIh1BE87a4UFCwgSw6YvqeAYG6SN1djQHoiLheyWGfyMcvvq1yWMp3bvFiu7tbM0jwjgfmf2LXmOmJrvT/zfOfciF/RAE5Yoa7tCfh9B+UiLASCV81cEcGBZq+XYMBNxSaBPRBZf+Sd9kPi4clqqOzv5To0bUeAbxG2IY5bvDRc6Mwzhm8Wbbz6crMBJr93ayD8MZ06u4Y/ZdYZPocf5UjxaOQBAAA="
)!

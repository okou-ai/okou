import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatCommandContractTests: XCTestCase {
  func testStopRecallsPendingUserInputAndInterruptsActiveRun() async throws {
    let commands = Mutex<[CapturedControl]>([])
    let rows = [
      eventJSON(seq: 1, type: "input.prompt", payload: userPayload("First")),
      eventJSON(seq: 2, type: "input.prompt", run: nil, payload: userPayload("Follow-up")),
      eventJSON(seq: 3, type: "input.automation", run: nil)
    ]
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/chat-threads/\(fixtureThread)/event-snapshot"
      where request.httpMethod == "GET" && request.url?.query == nil:
        return ChatHTTPResponse(
          status: 404,
          body: #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#)
      case "/api/chat-threads/\(fixtureThread)/event-rows":
        let (after, limit) = try requireChatEventRowsRequest(request, threadID: fixtureThread) {
          (1...rows.count).contains($0) ? eventIdentity($0) : nil
        }
        let page = rows.dropFirst(after).prefix(limit)
        let last = after + page.count
        return ChatHTTPResponse(
          body: """
            {"rows":[\(page.joined(separator: ","))],"cursor":{"lastEventId":"\(eventIdentity(last))","lastSeqId":\(last)},"hasMore":\(last < rows.count)}
            """)
      case "/api/chat/events":
        guard matchesChatRequest(request, method: "POST", path: "/api/chat/events"),
          let control = try? JSONDecoder().decode(
            CapturedControl.self, from: chatRequestBody(request)),
          control.threadId == fixtureThread
        else { throw URLError(.unsupportedURL) }
        commands.withLock { $0.append(control) }
        return try ChatHTTPResponse(status: 201, json: ["threadId": fixtureThread])
      default: throw URLError(.unsupportedURL)
      }
    }
    try await fixture.commands.stop(
      thread: sampleThread())
    XCTAssertEqual(
      commands.withLock { $0.compactMap(\.revokesEventId) }, [eventIdentity(2), eventIdentity(3)])
    XCTAssertEqual(commands.withLock { $0.compactMap(\.interruptsRunId) }, [fixtureRun])
  }
}

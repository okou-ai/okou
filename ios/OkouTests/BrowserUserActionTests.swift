import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class BrowserUserActionTests: XCTestCase {
  func testRejectedInputCanBeCorrectedBeforeReturningToChat() async throws {
    let card = try makeCard()
    let verified = await card.preflight()
    XCTAssertEqual(verified?.state, .pending)

    let rejected = await card.submit(values: [.scalar(key: "city", value: "X")])
    XCTAssertFalse(rejected)
    XCTAssertEqual(try card.stateStore.get(card.presentation).error, "City too short")

    let filled = await card.submit(values: [.scalar(key: "city", value: "Paris")])
    XCTAssertTrue(filled)
    guard case .action(let action) = try await card.stateStore.get(card.lookup).value else {
      return XCTFail("The completed request should remain readable")
    }
    XCTAssertEqual(action.state, .succeeded)
    XCTAssertEqual(action.callbackDelivered, true)
  }

  func testUncertainFillDoesNotReturnToChat() async throws {
    let card = try makeCard(outcome: .uncertain)
    let filled = await card.submit(values: [.scalar(key: "city", value: "Paris")])
    XCTAssertFalse(filled)
    guard case .action(let action) = try await card.stateStore.get(card.lookup).value else {
      return XCTFail("The uncertain result should be visible")
    }
    XCTAssertEqual(action.state, .uncertain)
    XCTAssertEqual(action.callbackDelivered, false)
  }

  func testFailedChatContinuationKeepsTheErrorVisible() async throws {
    let card = try makeCard(rejectCallback: true)
    let filled = await card.submit(values: [.scalar(key: "city", value: "Paris")])
    XCTAssertFalse(filled)
    let error = try XCTUnwrap(card.stateStore.get(card.presentation).error)
    XCTAssertTrue(error.contains("Access denied"))
  }

  private func makeCard(
    outcome: ChatBrowserUserAction.State = .succeeded, rejectCallback: Bool = false
  ) throws -> BrowserUserActionStore {
    let token = "vm0_browser_user_action_" + String(repeating: "A", count: 43)
    let path = "/api/browser/user-actions/\(token)"
    let state = Mutex(ChatBrowserUserAction.State.pending)
    let delivered = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "POST", path: "/api/chat/events") {
        try requireChatEventTarget(request, threadID: storeThreadID)
        let event = try JSONDecoder().decode(
          [String: MessageJSON].self, from: chatRequestBody(request))
        XCTAssertEqual(event["clientEventId"]?.string, storeEventID(1))
        XCTAssertEqual(event["prompt"]?.string, "Continue")
        if rejectCallback {
          return ChatHTTPResponse(status: 403, errorCode: "FORBIDDEN", message: "Access denied")
        }
        delivered.withLock { $0 = true }
        return ChatHTTPResponse(status: 201, body: #"{"threadId":"\#(storeThreadID)"}"#)
      }
      if matchesChatRequest(request, method: "POST", path: path + "/apply") {
        let body = try JSONDecoder().decode(
          [String: [[String: String]]].self, from: chatRequestBody(request))
        let field = try XCTUnwrap(body["values"]?.first)
        XCTAssertEqual(field["key"], "city")
        if field["value"] == "X" {
          return ChatHTTPResponse(
            status: 409, errorCode: "BROWSER_USER_ACTION_INVALID_VALUE", message: "City too short")
        }
        XCTAssertEqual(field["value"], "Paris")
        state.withLock { $0 = outcome }
      } else if !matchesChatRequest(request, method: "GET", path: path)
        && !matchesChatRequest(request, method: "POST", path: path + "/preflight")
      {
        throw URLError(.unsupportedURL)
      }
      let current = state.withLock { $0 }
      let completed = current == .pending ? "null" : "\"\(storeDate)\""
      return ChatHTTPResponse(
        body: """
          {"requestToken":"\(token)","threadId":"\(storeThreadID)","kind":"input",
          "state":"\(current.rawValue)","completedAt":\(completed),
          "siteOrigin":"https://shop.example.invalid","callbackDelivered":\(delivered.withLock { $0 }),
          "callbackIds":{
          "success":{"clientEventId":"\(storeEventID(1))","chatThreadSortEventId":"\(storeEventID(2))"},
          "cancellation":{"clientEventId":"\(storeEventID(3))","chatThreadSortEventId":"\(storeEventID(4))"}},
          "fields":[{"key":"city","label":"City","fieldKind":"text","required":true,
          "control":{"tagName":"INPUT","inputType":"text","minLength":2}}]}
          """)
    }
    let link = try XCTUnwrap(
      ChatBrowserUserActionLink.parse(
        "/browser/actions/\(token)?threadId=\(storeThreadID)&callbackPrompt=Continue",
        webURL: fixture.baseURL, threadID: storeThreadID))
    let client = fixture.client
    let card = BrowserUserActionStore(
      link: link,
      thread: ChatThread(
        id: storeThreadID, title: "Test", createdAt: .now, updatedAt: .now, sortAt: .now),
      commands: ChatCommands(client: client, sync: ChatSync(client: client)),
      client: client, graph: makeTestWorkspaceGraph(), didFail: { _ in }, didContinue: {})
    addTeardownBlock { @MainActor in
      card.close()
      fixture.session.invalidateAndCancel()
    }
    card.activate()
    return card
  }
}

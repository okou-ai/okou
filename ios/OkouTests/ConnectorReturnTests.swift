import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ConnectorReturnTests: XCTestCase {
  private typealias API = ConnectorHTTPFixtures
  private let poll = HTTPResponseGate()
  private let action = ChatConnectorAction.configuration(target: .builtin("slack"), threadID: nil)
  private let ticket = String(repeating: "t", count: 43)

  private func start() async throws -> ConnectorActionStore {
    let expected = ticket
    let submitted = Mutex(false)
    let http = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "POST", path: "/api/connectors/slack/oauth/start") {
        return .init(
          body: """
            {"authorizationUrl":"https://provider.invalid/oauth","oauthAttemptId":"\(API.attemptID)"}
            """)
      }
      if matchesChatRequest(request, method: "POST", path: "/api/connector-oauth/complete") {
        struct Return: Decodable {
          let attemptId: String
          let ticket: String
        }
        let body = try JSONDecoder().decode(Return.self, from: chatRequestBody(request))
        XCTAssertEqual(body.attemptId, API.attemptID)
        XCTAssertEqual(body.ticket, expected)
        submitted.withLock {
          XCTAssertFalse($0, "A repeated link cannot submit the grant twice")
          $0 = true
        }
        return .init(body: #"{"status":"success","username":null}"#)
      }
      if API.matchesBuiltinRead(
        request, path: "/api/connector-accounts/oauth-completions/\(API.attemptID)", slug: "slack")
      {
        guard submitted.withLock({ $0 }) else {
          return .init(status: 404, errorCode: "NOT_FOUND", message: "No receipt")
        }
        return .init(body: #"{"connectionId":"\#(API.accountID)"}"#)
      }
      guard
        let response = try API.response(
          request, connected: submitted.withLock { $0 }, grantKind: "auth-code")
      else { throw URLError(.unsupportedURL) }
      return response
    }
    let gate = poll
    let store = ConnectorActionStore(
      service: ChatConnectorService(client: http.client), graph: makeTestWorkspaceGraph(),
      didContinue: {}, didFail: { XCTFail("\($0)") }, pollSleep: { _ in await gate.wait() })
    addTeardownBlock { @MainActor in
      store.close()
      gate.open()
    }
    store.activate(action)
    // The workspace graph publishes the attempt before its observable URL exists.
    try await waitForBusinessResult(watching: store) { store.active != nil }
    let flow = try XCTUnwrap(store.active)
    try await waitForBusinessResult { flow.browserURL != nil }
    return store
  }

  private func link(_ attempt: String) throws -> URL {
    let host = try XCTUnwrap(
      Bundle.main.object(forInfoDictionaryKey: "ConnectorCallbackHost") as? String)
    return try XCTUnwrap(
      URL(
        string:
          "https://\(host)/native/connector-authorization?attemptId=\(attempt)#ticket=\(ticket)"))
  }

  func testOnlyTheActiveAttemptCanConnectAndDuplicateLinksSubmitOnce() async throws {
    let store = try await start()
    store.receiveProviderReturn(try link(API.siblingID))
    XCTAssertNotNil(store.active?.browserURL)
    let url = try link(API.attemptID)
    store.receiveProviderReturn(url)
    store.receiveProviderReturn(url)
    poll.open()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(store.notices[action.id], String(localized: "Account connected."))
  }

  func testAttemptOnlyReturnWithoutAReceiptEndsAsCanceled() async throws {
    let store = try await start()
    let recovery = try XCTUnwrap(
      URL(string: "ai.okou.ios://connector-authorization/\(API.attemptID)"))
    store.receiveProviderReturn(recovery)
    poll.open()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(store.notices[action.id], String(localized: "Authorization canceled."))
  }

  func testLeavingTheWorkspaceDiscardsThePendingReturn() async throws {
    let store = try await start()
    let url = try link(API.attemptID)
    store.receiveProviderReturn(url)
    store.close()
    poll.open()
    store.receiveProviderReturn(url)
    XCTAssertNil(store.active)
    XCTAssertEqual(store.notices[action.id], String(localized: "Authorization canceled."))
  }
}

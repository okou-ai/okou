import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatModelConfigurationTests: XCTestCase {
  func testAutoSelectionWritesExplicitNull() async throws {
    let requests = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture.api(
      onHandledRequest: { request in
        requests.withLock { $0.append(request) }
      },
      handler: { request in
        if request.httpMethod == "POST",
          request.url?.path == "/api/chat-threads/\(ModelHTTPFixtures.threadID)/model-selection"
        {
          return ChatHTTPResponse(status: 204, body: "")
        }
        return try ModelHTTPFixtures.response(request)
      })
    let service = ChatModelService(client: fixture.client)
    let configuration = try await service.load()
    XCTAssertEqual(configuration.defaultSelection.model, "codex-model")
    try await service.save(ChatModelSelection(), effort: nil, threadID: ModelHTTPFixtures.threadID)
    let body = try XCTUnwrap(requests.withLock { $0.last }).bodyObject()
    XCTAssertTrue(body["model"] is NSNull)
    XCTAssertTrue(body["codexServiceTier"] is NSNull)
    XCTAssertNil(body["reasoningEffort"])
  }

  func testSubscriptionWindowsAndAccountMutationsUseConcreteOwnedIdentity() async throws {
    let requests = Mutex<[URLRequest]>([])
    let accountPath = "/api/me/model-provider-accounts/\(ModelHTTPFixtures.accountID)"
    let fixture = ChatHTTPFixture.api(
      onHandledRequest: { request in
        requests.withLock { $0.append(request) }
      },
      handler: { request in
        switch (request.httpMethod, request.url?.path) {
        case ("GET", "/api/me/3rd-party-subscriptions"):
          return ChatHTTPResponse(body: ModelHTTPFixtures.subscriptions)
        case ("POST", accountPath + "/subscription-reset"):
          return ChatHTTPResponse(body: "{\"outcome\":\"reset\"}")
        case ("POST", accountPath + "/activate"), ("DELETE", accountPath):
          return ChatHTTPResponse(status: 204, body: "")
        default: throw URLError(.unsupportedURL)
        }
      })
    let service = PersonalSubscriptionService(client: fixture.client)
    let accounts = try await service.list()
    let account = try XCTUnwrap(accounts.first)
    XCTAssertEqual(account.limitingWindow?.remaining, 30)
    XCTAssertEqual(account.subscriptionResetCredits, 2)
    try await service.activate(id: account.id)
    _ = try await service.reset(id: account.id, idempotencyKey: ModelHTTPFixtures.threadID)
    try await service.disconnect(id: account.id)
    XCTAssertEqual(
      requests.withLock { $0.suffix(3).map { $0.url!.path } },
      [
        "/api/me/model-provider-accounts/\(account.id)/activate",
        "/api/me/model-provider-accounts/\(account.id)/subscription-reset",
        "/api/me/model-provider-accounts/\(account.id)"
      ])
  }
}

extension URLRequest {
  fileprivate func bodyObject() throws -> [String: Any] {
    try XCTUnwrap(JSONSerialization.jsonObject(with: chatRequestBody(self)) as? [String: Any])
  }
}

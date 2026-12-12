import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatModelConfigurationTests: XCTestCase {
  func testModelFixtureRejectsWritesToTheModelReadEndpoint() async throws {
    let reports = Mutex<[String]>([])
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { message in reports.withLock { $0.append(message) } },
      handler: ModelHTTPFixtures.response)
    let url = fixture.baseURL.appending(path: "api/v2/models")
    var request = URLRequest(url: url)
    request.httpMethod = "PUT"
    do {
      _ = try await fixture.session.data(for: request)
      XCTFail("A model read must require GET")
    } catch let error as URLError {
      XCTAssertEqual(error.code, .unsupportedURL)
    }
    let report = try XCTUnwrap(reports.withLock { $0.first })
    XCTAssertTrue(report.contains("PUT \(url.absoluteString)"))
    let configuration = try await ChatModelService(client: fixture.client).load()
    XCTAssertEqual(configuration.defaultSelection.model, "codex-model")
  }

  func testServerNarrowedEffortsPreserveSavedPreferenceWithoutDestroyingIt() async throws {
    let fixture = ChatHTTPFixture { request in
      try ModelHTTPFixtures.response(request)
    }
    let configuration = try await ChatModelService(client: fixture.client).load()
    let selection = configuration.defaultSelection
    XCTAssertEqual(selection.model, "codex-model")
    XCTAssertEqual(selection.modelSettings["codex-model"]?.effort, "ultra")
    XCTAssertEqual(
      configuration.efforts(for: selection), ["low", "medium", "high", "xhigh", "max"])
    XCTAssertEqual(configuration.effectiveEffort(for: selection), "medium")
    XCTAssertNil(configuration.requestedEffort(for: selection))
    XCTAssertEqual(configuration.fastMultiplier(selection.model), 3.75)
    var claude = selection
    claude.model = "claude-model"
    XCTAssertEqual(configuration.efforts(for: claude), ["low", "medium", "high", "extra", "max"])
    XCTAssertEqual(configuration.effectiveEffort(for: claude), "extra")
    XCTAssertFalse(configuration.canUseFast(claude))
    XCTAssertEqual(
      configuration.resolved(ChatModelSelection(model: "unavailable")).model, "unavailable")
  }

  func testServerAdvertisedUltraEffortRestoresSavedPreference() async throws {
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "GET", request.url?.path == "/api/v2/models" {
        return ChatHTTPResponse(
          body: ModelHTTPFixtures.userModels.replacingOccurrences(
            of: "\"efforts\":[\"low\",\"medium\",\"high\",\"xhigh\",\"max\"]",
            with: "\"efforts\":[\"low\",\"medium\",\"high\",\"xhigh\",\"max\",\"ultra\"]"))
      }
      return try ModelHTTPFixtures.response(request)
    }
    let configuration = try await ChatModelService(client: fixture.client).load()
    XCTAssertEqual(configuration.effectiveEffort(for: configuration.defaultSelection), "ultra")
    XCTAssertEqual(configuration.requestedEffort(for: configuration.defaultSelection), "ultra")
  }

  func testAutoSelectionWritesExplicitNull() async throws {
    let requests = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture(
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

  func testExplicitNewChatChoiceIsSavedAtCreationAndSendsCarryNoModelSettings() async throws {
    let requests = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture(
      onHandledRequest: { request in
        requests.withLock { $0.append(request) }
      },
      handler: { request in
        switch request.url!.path {
        case "/api/chat-threads" where request.httpMethod == "POST":
          return ChatHTTPResponse(
            body:
              "{\"id\":\"\(ModelHTTPFixtures.threadID)\",\"createdAt\":\"2026-10-20T00:00:00Z\",\"selectedModel\":\"claude-model\"}"
          )
        case "/api/chat/events" where request.httpMethod == "POST":
          return ChatHTTPResponse(body: "{\"threadId\":\"\(ModelHTTPFixtures.threadID)\"}")
        case "/api/chat-threads/\(ModelHTTPFixtures.threadID)/connector-selections"
        where request.httpMethod == "GET":
          return ChatHTTPResponse(body: "{\"selections\":[]}")
        default: return try ModelHTTPFixtures.response(request)
        }
      })
    let commands = ChatCommands(client: fixture.client, sync: ChatSync(client: fixture.client))
    let choice = ChatModelSelection(
      model: "claude-model", modelSettings: ["claude-model": .init(effort: "extra")])
    let thread = try await commands.createThread(modelSelection: choice, reasoningEffort: "extra")
    let creation = try XCTUnwrap(
      requests.withLock { $0.first { $0.url?.path == "/api/chat-threads" } }
    ).bodyObject()
    XCTAssertEqual(creation["model"] as? String, "claude-model")
    XCTAssertEqual(creation["reasoningEffort"] as? String, "extra")
    XCTAssertEqual(thread.modelSettings["claude-model"]?.effort, "extra")
    _ = try await commands.send(thread: thread, text: "Example")
    let sendRequest = try XCTUnwrap(requests.withLock { $0.last })
    XCTAssertEqual(sendRequest.url?.path, "/api/chat/events")
    // Like Web, the chat's saved settings apply; a send never names a model.
    let send = try sendRequest.bodyObject()
    XCTAssertNil(send["model"])
    XCTAssertNil(send["runOptions"])
    XCTAssertFalse(requests.withLock { $0.contains { $0.httpMethod == "PUT" } })
  }

  func testSubscriptionWindowsAndAccountMutationsUseConcreteOwnedIdentity() async throws {
    let requests = Mutex<[URLRequest]>([])
    let accountPath = "/api/me/model-provider-accounts/\(ModelHTTPFixtures.accountID)"
    let fixture = ChatHTTPFixture(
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

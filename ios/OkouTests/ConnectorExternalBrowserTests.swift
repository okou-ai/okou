import ChatData
import ChatDataTestSupport
import Synchronization
import XCTest

@testable import Okou

private typealias FixtureData = ConnectorHTTPFixtures

private let githubAuthorizationCatalog = """
  {"connector":{"slug":"github","label":"GitHub","description":"Review repositories","connectNotice":null,"authMethods":[
    {"id":"oauth","label":"OAuth","grantKind":"auth-code","manualFields":[],"startOptions":[]}
  ]}}
  """

@MainActor
final class ConnectorExternalBrowserTests: XCTestCase {
  func testCustomOAuthReconnectWaitsForItsOwnReceiptBeforeContinuing() async throws {
    let accepted = Mutex(false)
    let prompts = Mutex<[String]>([])
    let fixture = ChatHTTPFixture { request in
      switch (request.httpMethod, request.url?.path) {
      case ("POST", "/api/custom-connectors/\(FixtureData.customID)/oauth2/start"):
        guard
          let body = try? JSONDecoder().decode(
            [String: [String: String]].self, from: chatRequestBody(request)),
          body["account"] == ["intent": "reconnect", "connectionId": FixtureData.accountID]
        else { throw URLError(.unsupportedURL) }
        let id = accepted.withLock { $0 } ? FixtureData.accountID : FixtureData.siblingID
        return ChatHTTPResponse(
          body: """
            {"result":"connected","connectionId":"\(id)"}
            """)
      case ("POST", "/api/chat/events"):
        struct Message: Decodable {
          let threadId: String
          let prompt: String
        }
        guard let message = try? JSONDecoder().decode(Message.self, from: chatRequestBody(request)),
          message.threadId == FixtureData.threadID
        else { throw URLError(.unsupportedURL) }
        prompts.withLock { $0.append(message.prompt) }
      case ("GET", "/api/connector-accounts/\(FixtureData.accountID)"):
        let query =
          request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }?
          .queryItems ?? []
        guard query.contains(URLQueryItem(name: "kind", value: "custom")),
          query.contains(URLQueryItem(name: "customConnectorId", value: FixtureData.customID))
        else { throw URLError(.unsupportedURL) }
      case ("GET", "/api/custom-connectors/\(FixtureData.customID)"),
        ("GET", "/api/chat-threads/\(FixtureData.threadID)/metadata"):
        break
      default: throw URLError(.unsupportedURL)
      }
      return try XCTUnwrap(
        FixtureData.response(request, connected: accepted.withLock { $0 }, customMode: "oauth"))
    }
    let store = store(fixture)
    defer { store.close() }
    store.activate(try descriptor(fixture, reconnect: true, custom: true))
    try await waitForBusinessResult(watching: store) {
      store.active != nil || store.activationError != nil
    }
    let flow = try XCTUnwrap(store.active, store.activationError ?? "Custom reconnect did not open")
    try await waitForBusinessResult { flow.error != nil && !flow.busy }
    XCTAssertTrue(flow.presentsForm)
    XCTAssertTrue(flow.canSubmit)
    XCTAssertTrue(prompts.withLock { $0.isEmpty })
    accepted.withLock { $0 = true }
    store.submit()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(prompts.withLock { $0 }, ["Continue"])
  }

  func testExactHttpsReconnectStartsDirectlyAndRequiresItsBackendReceipt() async throws {
    let scheduled = (1...2).map { expectation(description: "Attempt \($0) is waiting") }
    let starts = Mutex(0)
    let sleeps = Mutex(0)
    let connected = Mutex(false)
    let continued = Mutex(false)
    let clock = ConnectorPollingClock(didSchedule: { _ in
      let index = sleeps.withLock { value in
        defer { value += 1 }
        return value
      }
      guard scheduled.indices.contains(index) else { return XCTFail("Unexpected poll") }
      scheduled[index].fulfill()
    })
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      let account = FixtureData.account().replacingOccurrences(of: "slack", with: "github")
      if path == "/api/connector-catalog/github" {
        return ChatHTTPResponse(body: githubAuthorizationCatalog)
      }
      if path == "/api/connector-accounts/connections" {
        let account = connected.withLock { $0 } ? account : "null"
        return ChatHTTPResponse(
          body:
            "{\"connections\":\(account == "null" ? "[]" : "[\(account)]"),\"nextCursor\":null,\"defaultConnection\":\(account)}"
        )
      }
      if path == "/api/connector-accounts/\(FixtureData.accountID)" {
        return ChatHTTPResponse(body: account)
      }
      if request.httpMethod == "POST", path == "/api/connectors/github/oauth/start" {
        struct Body: Decodable {
          struct Account: Decodable {
            let intent: String
            let connectionId: String
          }
          let account: Account
        }
        let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
        XCTAssertEqual(body.account.intent, "reconnect")
        XCTAssertEqual(body.account.connectionId, FixtureData.accountID)
        let index = starts.withLock { value in
          value += 1
          return value
        }
        let id = index == 1 ? FixtureData.attemptID : FixtureData.siblingID
        return ChatHTTPResponse(
          body:
            "{\"authorizationUrl\":\"https://github.com/login/oauth/authorize?attempt=\(index)\",\"oauthAttemptId\":\"\(id)\",\"nativeCallbackUrl\":\"https://app.okou.ai/native/connector-authorization?attemptId=\(id)\"}"
        )
      }
      let issued = starts.withLock { $0 }
      let activeID = issued == 1 ? FixtureData.attemptID : FixtureData.siblingID
      if issued > 0,
        FixtureData.matchesBuiltinRead(
          request, path: "/api/connector-accounts/oauth-completions/\(activeID)", slug: "github")
      {
        return connected.withLock { $0 }
          ? ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
          : ChatHTTPResponse(status: 404, body: "{}")
      }
      throw APIClientError.invalidResponse
    }
    let store = ConnectorActionStore(
      service: ChatConnectorService(client: fixture.client), graph: makeTestWorkspaceGraph(),
      didContinue: { continued.withLock { $0 = true } }, didFail: { _ in },
      pollSleep: clock.sleep)
    defer { store.close() }
    store.activate(
      .configuration(target: .builtin("github"), threadID: nil, connectionID: FixtureData.accountID)
    )
    await fulfillment(of: [scheduled[0]], timeout: 3)
    let flow = try XCTUnwrap(store.active)
    let firstReturn = try XCTUnwrap(flow.session?.nativeCallbackUrl)
    let firstBrowser = try XCTUnwrap(flow.browserURL)
    store.receiveProviderReturn(
      try XCTUnwrap(
        URL(
          string:
            "https://evil.invalid/native/connector-authorization?attemptId=\(FixtureData.attemptID)"
        )))
    XCTAssertEqual(flow.browserURL, firstBrowser)
    store.receiveProviderReturn(firstReturn)
    XCTAssertNil(flow.browserURL)
    XCTAssertNotNil(flow.session)
    clock.advance(.seconds(2))
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertFalse(continued.withLock { $0 })

    store.activate(
      .configuration(target: .builtin("github"), threadID: nil, connectionID: FixtureData.accountID)
    )
    await fulfillment(of: [scheduled[1]], timeout: 3)
    let nextFlow = try XCTUnwrap(store.active)
    let nextBrowser = try XCTUnwrap(nextFlow.browserURL)
    store.receiveProviderReturn(firstReturn)
    XCTAssertEqual(nextFlow.browserURL, nextBrowser)
    let nextReturn = try XCTUnwrap(nextFlow.session?.nativeCallbackUrl)
    connected.withLock { $0 = true }
    store.receiveProviderReturn(nextReturn)
    clock.advance(.seconds(2))
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertTrue(continued.withLock { $0 })
  }

  func testExternalBrowserLaunchFailureCanRetryAndIgnoresTheRetiredAttempt() async throws {
    let scheduled = (1...2).map { expectation(description: "Authorization \($0) polling started") }
    let sleeps = Mutex(0)
    let clock = ConnectorPollingClock(didSchedule: { _ in
      let index = sleeps.withLock { value in
        defer { value += 1 }
        return value
      }
      guard scheduled.indices.contains(index) else { return XCTFail("Unexpected poll") }
      scheduled[index].fulfill()
    })
    let attempts = Mutex(0)
    let connected = Mutex(false)
    let continued = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST", request.url!.path == "/api/connectors/slack/oauth/start" {
        let index = attempts.withLock { value in
          value += 1
          return value
        }
        let id = index == 1 ? FixtureData.attemptID : FixtureData.siblingID
        return ChatHTTPResponse(
          body:
            "{\"authorizationUrl\":\"https://auth.example.invalid/start?attempt=\(index)\",\"oauthAttemptId\":\"\(id)\"}"
        )
      }
      if attempts.withLock({ $0 }) == 2,
        FixtureData.matchesBuiltinRead(
          request, path: "/api/connector-accounts/oauth-completions/\(FixtureData.siblingID)",
          slug: "slack")
      {
        connected.withLock { $0 = true }
        return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
      }
      return try XCTUnwrap(
        FixtureData.response(request, connected: connected.withLock { $0 }, grantKind: "auth-code"))
    }
    let store = ConnectorActionStore(
      service: ChatConnectorService(client: fixture.client), graph: makeTestWorkspaceGraph(),
      didContinue: { continued.withLock { $0 = true } }, didFail: { _ in },
      pollSleep: clock.sleep)
    defer { store.close() }
    store.activate(.configuration(target: .builtin("slack"), threadID: nil))
    await fulfillment(of: [scheduled[0]], timeout: 3)
    let flow = try XCTUnwrap(store.active)
    let retiredURL = try XCTUnwrap(flow.browserURL)
    store.browserOpenFailed(flow: flow, url: retiredURL)
    XCTAssertTrue(flow.canSubmit)
    XCTAssertNotNil(flow.error)
    XCTAssertFalse(continued.withLock { $0 })
    store.submit()
    await fulfillment(of: [scheduled[1]], timeout: 3)
    let retryURL = try XCTUnwrap(flow.browserURL)
    XCTAssertNotEqual(retryURL, retiredURL)
    store.browserOpenFailed(flow: flow, url: retiredURL)
    XCTAssertEqual(flow.browserURL, retryURL)
    clock.advance(.seconds(2))
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertTrue(connected.withLock { $0 })
    XCTAssertTrue(continued.withLock { $0 })
  }
}

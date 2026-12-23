import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

private typealias FixtureData = ConnectorHTTPFixtures

@MainActor
final class ConnectorReceiptTests: XCTestCase {
  func testManagedConnectorMustConfirmTheRequestedAccountBeforeDismissal() async throws {
    for (brand, reconnect, receipt) in [
      ("feishu", false, FixtureData.siblingID),
      ("feishu", false, FixtureData.accountID),
      ("lark", true, FixtureData.accountID)
    ] {
      try await verify(brand: brand, initiallyConnected: reconnect, receiptID: receipt)
    }
  }

  nonisolated private static func managedConnector(brand: String, accountID: String?) -> String {
    let account = accountID.map { #","connectedAccountId":"\#($0)""# } ?? ""
    return """
      {"id":"\(FixtureData.customID)","slug":"_\(brand)","displayName":"Managed workspace",
       "kind":"http","prefixTemplates":["https://\(brand).example.invalid/"],"authMode":"oauth",
       "oauthConfig":{"providerAdapter":"feishu","clientId":"managed-\(brand)",
                      "authorizationUrl":"https://\(brand).example.invalid/authorize",
                      "tokenUrl":"https://\(brand).example.invalid/token","tokenEndpointAuthMethod":"client_secret_post",
                      "pkceMethod":"none","scopes":[],"authorizationParams":{}},
       "fields":[],"headerInjections":[],"queryInjections":[],"storageVersion":1,
       "createdAt":"2026-10-21T00:00:00Z","updatedAt":"2026-10-21T00:00:00Z",
       "missingRequiredFields":[],"configuredFieldKeys":[],"connected":\(accountID != nil)\(account)}
      """
  }

  private func verify(brand: String, initiallyConnected: Bool, receiptID: String) async throws {
    let connected = Mutex(initiallyConnected)
    let starts = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      let path = try XCTUnwrap(request.url?.path)
      switch path {
      case "/api/custom-connectors", "/api/custom-connectors/\(FixtureData.customID)":
        guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
        let isConnected = connected.withLock { $0 }
        let connector = Self.managedConnector(
          brand: brand, accountID: isConnected ? FixtureData.accountID : nil)
        let body = path == "/api/custom-connectors" ? "{\"connectors\":[\(connector)]}" : connector
        return ChatHTTPResponse(body: body)
      case "/api/custom-connectors/\(FixtureData.customID)/oauth2/start"
      where request.httpMethod == "POST":
        let body = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSDictionary
        let intent =
          initiallyConnected
          ? ["intent": "reconnect", "connectionId": FixtureData.accountID] : ["intent": "add"]
        XCTAssertEqual(body, ["account": intent])
        starts.withLock { $0 += 1 }
        connected.withLock { $0 = true }
        let connector = Self.managedConnector(brand: brand, accountID: receiptID)
        return ChatHTTPResponse(
          body: """
            {"result":"connected","connectionId":"\(receiptID)","connector":\(connector)}
            """)
      case "/api/chat-threads/\(FixtureData.threadID)/metadata" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: FixtureData.metadata)
      default:
        throw URLError(.unsupportedURL)
      }
    }
    let store = ConnectorActionStore(
      service: ChatConnectorService(client: fixture.client), graph: makeTestWorkspaceGraph(),
      didContinue: {}, didFail: { _ in })
    defer { store.close() }
    let action: ChatConnectorAction
    if initiallyConnected {
      action = .configuration(
        target: .custom(FixtureData.customID),
        threadID: FixtureData.threadID, connectionID: FixtureData.accountID)
    } else {
      action = try XCTUnwrap(
        ChatConnectorAction.parse(
          "/connectors/_\(brand)/connect", webURL: fixture.baseURL,
          threadID: FixtureData.threadID))
    }
    store.activate(action)
    try await waitForBusinessResult(watching: store) {
      store.active != nil || store.activationError != nil
    }
    let flow = try XCTUnwrap(store.active)
    store.submit()
    try await waitForBusinessResult { !flow.busy }
    XCTAssertEqual(starts.withLock { $0 }, 1)
    if receiptID == FixtureData.accountID {
      XCTAssertNil(flow.error)
      XCTAssertNil(store.active)
    } else {
      XCTAssertNotNil(flow.error)
      XCTAssertNotNil(store.active)
    }
  }

  func testOnlyTheIssuedNativeCallbackCanCompleteTheConnection() async throws {
    for (slug, denial) in [("dropbox", false), ("tiktok", false), ("tiktok", true)] {
      let launched = expectation(description: "Provider launched")
      let exchanged = denial ? nil : expectation(description: "Code exchanged")
      let schedules = Mutex(0)
      let clock = ConnectorPollingClock(didSchedule: { _ in
        let index = schedules.withLock {
          $0 += 1
          return $0
        }
        if index == 1 { launched.fulfill() } else { exchanged?.fulfill() }
      })
      let provider = ProviderApplication()
      let responses = ProviderAuthorizationFixture(slug: slug)
      let fixture = ChatHTTPFixture.api { try responses.response($0) }
      let continued = Mutex(0)
      let store = ConnectorActionStore(
        service: ChatConnectorService(client: fixture.client), graph: makeTestWorkspaceGraph(),
        didContinue: { continued.withLock { $0 += 1 } },
        didFail: { _ in if !denial { XCTFail("Authorization failed") } },
        providerApplication: provider, pollSleep: clock.sleep)
      defer { store.close() }
      store.activate(.configuration(target: .builtin(slug), threadID: nil))
      try await waitForBusinessResult(watching: store) { store.active != nil }
      store.submit()
      await fulfillment(of: [launched], timeout: 3)
      let flow = try XCTUnwrap(store.active)
      XCTAssertEqual(provider.request?.provider, slug)
      let dropbox = slug == "dropbox"
      let app = dropbox ? "dbapi-2://1/connect" : "https://www.tiktok.com/opensdk/oauth/"
      XCTAssertEqual(
        provider.request?.appURLs.first?.absoluteString.components(separatedBy: "?").first, app)
      let callback =
        dropbox ? "db-42://1/connect" : "https://app.okou.ai/connectors/tiktok/callback"
      let code = dropbox ? "oauth_code=provider-code" : "code=provider-code"
      store.receiveProviderReturn(URL(string: "\(callback)?state=unrelated&\(code)")!)
      XCTAssertEqual(continued.withLock { $0 }, 0)
      let result = denial ? "error=access_denied" : code
      store.receiveProviderReturn(URL(string: "\(callback)?state=server-state&\(result)")!)
      if let exchanged {
        await fulfillment(of: [exchanged], timeout: 3)
        clock.advance(.seconds(2))
        try await waitForBusinessResult(watching: store) { store.active == nil }
        XCTAssertEqual(continued.withLock { $0 }, 1)
        XCTAssertEqual(responses.callbacks.withLock { $0 }, 1)
      } else {
        try await waitForBusinessResult { flow.error != nil }
        XCTAssertNil(flow.browserURL)
        XCTAssertTrue(flow.canSubmit)
        XCTAssertEqual(continued.withLock { $0 }, 0)
      }
      XCTAssertEqual(responses.starts.withLock { $0 }, 1)
    }
  }
}

@MainActor
private final class ProviderApplication: ConnectorProviderApplication {
  let dropboxAppKey: String? = "42"
  var request: ConnectorProviderRequest?
  func supports(_ target: ChatConnectorTarget) -> Bool { true }
  func authorize(_ request: ConnectorProviderRequest) async throws -> ConnectorProviderLaunch {
    self.request = request
    return .opened
  }
}

private final class ProviderAuthorizationFixture: Sendable {
  let completed = Mutex(false)
  let starts = Mutex(0)
  let callbacks = Mutex(0)
  let slug: String
  let authorizationURL: String

  init(slug: String) {
    self.slug = slug
    let endpoint =
      slug == "dropbox"
      ? "https://www.dropbox.com/oauth2/authorize" : "https://www.tiktok.com/v2/auth/authorize/"
    let callback = Self.callback(slug)
    var components = URLComponents(string: endpoint)!
    components.queryItems = [
      URLQueryItem(name: "client_id", value: "42"),
      URLQueryItem(name: "client_key", value: "42"),
      URLQueryItem(name: "state", value: "server-state"),
      URLQueryItem(name: "response_type", value: "code"),
      URLQueryItem(name: "scope", value: "read"),
      URLQueryItem(name: "redirect_uri", value: callback),
      URLQueryItem(name: "code_challenge", value: "server-challenge"),
      URLQueryItem(name: "code_challenge_method", value: "S256"),
      URLQueryItem(name: "token_access_type", value: "offline")
    ]
    authorizationURL =
      components.url!.absoluteString
  }

  static func callback(_ slug: String) -> String {
    slug == "dropbox" ? "db-42://2/token" : "https://app.okou.ai/connectors/tiktok/callback"
  }

  func response(_ request: URLRequest) throws -> ChatHTTPResponse {
    let path = request.url!.path
    if path == "/api/connectors/\(slug)/oauth/start" {
      struct Body: Decodable {
        struct Account: Decodable { let intent: String }
        let account: Account
        let nativeAppAuthorization: String?
        let nativeAppClientId: String?
        let callbackTarget: String
      }
      let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
      XCTAssertEqual(body.account.intent, "add")
      XCTAssertEqual(body.nativeAppAuthorization, "ios")
      XCTAssertEqual(body.nativeAppClientId, slug == "dropbox" ? "42" : nil)
      XCTAssertEqual(body.callbackTarget, "app")
      starts.withLock { $0 += 1 }
      let native =
        #""nativeAppAuthorization":{"provider":"\#(slug)","callbackUrl":"\#(Self.callback(slug))","exchangeUrl":"https://app.okou.ai/connectors/\#(slug)/callback"}"#
      return ChatHTTPResponse(
        body: """
          {"authorizationUrl":"\(authorizationURL)","oauthAttemptId":"\(FixtureData.attemptID)",\(native)}
          """)
    }
    if path == "/api/connectors/\(slug)/callback" {
      let items = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)!.queryItems!
      XCTAssertEqual(items.first { $0.name == "state" }?.value, "server-state")
      XCTAssertEqual(items.first { $0.name == "responseMode" }?.value, "json")
      callbacks.withLock { $0 += 1 }
      if items.contains(where: { $0.name == "error" }) {
        return ChatHTTPResponse(body: "{\"status\":\"error\",\"message\":\"Access denied\"}")
      }
      XCTAssertEqual(items.first { $0.name == "code" }?.value, "provider-code")
      completed.withLock { $0 = true }
      return ChatHTTPResponse(body: "{\"status\":\"success\",\"username\":\"Native user\"}")
    }
    if FixtureData.matchesBuiltinRead(
      request, path: "/api/connector-accounts/oauth-completions/\(FixtureData.attemptID)",
      slug: slug)
    {
      return completed.withLock { $0 }
        ? ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
        : ChatHTTPResponse(status: 404, errorCode: "NOT_FOUND", message: "Pending")
    }
    if path == "/api/connector-catalog/\(slug)" {
      return ChatHTTPResponse(body: FixtureData.catalog(grantKind: "auth-code", slug: slug))
    }
    if path == "/api/connector-accounts/\(FixtureData.accountID)" {
      return ChatHTTPResponse(
        body: FixtureData.account().replacingOccurrences(of: "slack", with: slug))
    }
    throw URLError(.unsupportedURL)
  }
}

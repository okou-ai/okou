import CCState
import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class PersonalSubscriptionTests: XCTestCase {
  private static let sessions = "/api/model-providers/grok/device-auth/sessions"

  private func subscriptions(
    _ fixture: ChatHTTPFixture, now: @escaping @Sendable () -> Date = { Date() },
    sleep: @escaping @Sendable (Duration) async throws -> Void
  ) async -> PersonalSubscriptionStore {
    let models = ChatModelStore(client: fixture.client, didFail: { XCTFail("\($0)") })
    await models.load()
    let store = PersonalSubscriptionStore(
      client: fixture.client, stateStore: models.stateStore, features: models.featureSwitches,
      authNow: now, authSleep: sleep, didFail: { XCTFail("\($0)") })
    addTeardownBlock { @MainActor in
      store.close()
      models.close()
    }
    return store
  }

  func testGrokApprovalUsesRevisedPollingIntervalAndRefreshesTheConnectedAccount() async throws {
    let path = Self.sessions
    let browser = HTTPResponseGate()
    defer { browser.open() }
    let waits = Mutex<[Duration]>([])
    let ticks = Mutex(0)
    let http = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/feature-switches/enabled"):
        return .init(body: #"{"enabled":["subscriptionLinkingEntry","_grokSubscription"]}"#)
      case ("POST", path):
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body, ["scope": "personal", "mode": "add"])
        return .init(
          body: """
            {"sessionToken":"initial","browserUrl":"https://auth.example.invalid/verify",
             "verificationCode":"DEMO-1234","expiresIn":300,"interval":2}
            """)
      case ("POST", path + "/complete"):
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body, ["sessionToken": "initial"])
        let first = ticks.withLock {
          $0 += 1
          return $0 == 1
        }
        return .init(
          body: first ? #"{"status":"pending","interval":7}"# : #"{"status":"complete"}"#)
      case ("GET", "/api/me/model-providers"):
        return .init(
          body: """
            {"modelProviders":[{"id":"\(ModelHTTPFixtures.accountID)","type":"grok","isActive":true,
               "needsReconnect":false,"accountLabel":"work"}]}
            """)
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let store = await subscriptions(http) { delay in
      waits.withLock { $0.append(delay) }
      await browser.wait()
    }
    XCTAssertTrue(try store.stateStore.get(store.connectionOptions).contains(.grok))
    store.start(type: .grok)
    try await waitForBusinessResult(watching: store.authorization.value, in: store.stateStore) {
      store.phase == .pending
    }
    XCTAssertEqual(store.browserURL?.host, "auth.example.invalid")
    XCTAssertEqual(store.verificationCode, "DEMO-1234")
    browser.open()
    try await waitForBusinessResult(watching: store.resources.confirmed, in: store.stateStore) {
      store.accounts.first?.id == ModelHTTPFixtures.accountID
    }
    XCTAssertEqual(store.phase, .complete)
    XCTAssertEqual(waits.withLock { $0 }, [.seconds(2), .seconds(7)])
    XCTAssertNil(store.verificationCode)
    XCTAssertNil(store.browserURL)
  }

  func testDismissingDuringApprovalRefreshesAnAccountAlreadyLinkedByTheServer() async throws {
    let path = Self.sessions
    let linked = Mutex(false)
    let published = expectation(description: "The server linked the account before replying")
    let approval = HTTPResponseGate()
    defer { approval.open() }
    let http = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/feature-switches/enabled"):
        return .init(body: #"{"enabled":["subscriptionLinkingEntry","_grokSubscription"]}"#)
      case ("GET", "/api/me/model-providers"):
        guard linked.withLock({ $0 }) else { return .init(body: #"{"modelProviders":[]}"#) }
        return .init(
          body: """
            {"modelProviders":[{"id":"\(ModelHTTPFixtures.accountID)","type":"grok",
               "isActive":true,"needsReconnect":false}]}
            """)
      case ("POST", path):
        return .init(
          body: """
            {"sessionToken":"grant","browserUrl":"https://auth.example.invalid",
             "verificationCode":"DEMO-1234","expiresIn":300,"interval":2}
            """)
      case ("POST", path + "/complete"):
        linked.withLock { $0 = true }
        published.fulfill()
        await approval.wait()
        return .init(body: #"{"status":"complete"}"#)
      case ("POST", path + "/cancel"):
        return .init(body: #"{"status":"cancelled"}"#)
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let store = await subscriptions(http) { _ in }
    let initial = try await store.readAccounts(force: true)
    XCTAssertTrue(initial.isEmpty)
    store.start(type: .grok)
    await fulfillment(of: [published], timeout: 3)
    store.cancelAuth()
    approval.open()
    try await waitForBusinessResult(watching: store.resources.confirmed, in: store.stateStore) {
      store.accounts.first?.id == ModelHTTPFixtures.accountID
    }
    XCTAssertEqual(store.phase, .idle)
    XCTAssertNil(store.verificationCode)
  }

  func testReconnectWithAddDisabledExpiresOnReturnAndCanRestartBeforeClosing() async throws {
    let path = Self.sessions
    let now = Mutex(Date())
    let attempts = Mutex(0)
    let cancelled = Mutex<Set<String>>([])
    let cancelling = expectation(description: "The expired session is being cancelled")
    let cleanup = HTTPResponseGate()
    let second = HTTPResponseGate()
    defer {
      cleanup.open()
      second.open()
    }
    let http = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/me/model-providers"):
        return .init(
          body: """
            {"modelProviders":[{"id":"\(ModelHTTPFixtures.accountID)","type":"grok",
               "isActive":true,"needsReconnect":true}]}
            """)
      case ("POST", path):
        let fields = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(
          fields,
          ["mode": "reconnect", "scope": "personal", "modelProviderId": ModelHTTPFixtures.accountID]
        )
        let attempt = attempts.withLock {
          $0 += 1
          return $0
        }
        return .init(
          body: """
            {"sessionToken":"flow-\(attempt)","browserUrl":"https://auth.example.invalid",
             "verificationCode":"code-\(attempt)","expiresIn":60,"interval":3}
            """)
      case ("POST", path + "/cancel"):
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        let token = try XCTUnwrap(body["sessionToken"])
        if token == "flow-1" {
          cancelling.fulfill()
          await cleanup.wait()
          XCTAssertFalse(Task.isCancelled)
        }
        cancelled.withLock { _ = $0.insert(token) }
        return .init(body: #"{"status":"cancelled"}"#)
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let store = await subscriptions(
      http, now: { now.withLock { $0 } },
      sleep: { _ in
        if attempts.withLock({ $0 }) == 1 {
          now.withLock { $0.addTimeInterval(61) }
        } else {
          await second.wait()
        }
      })
    XCTAssertEqual(try store.stateStore.get(store.connectionOptions), [.codex, .claude])
    let started = await store.reconnect(type: .grok)
    XCTAssertTrue(started)
    try await waitForBusinessResult(watching: store.authorization.value, in: store.stateStore) {
      store.phase == .expired
    }
    XCTAssertNil(store.verificationCode)
    await fulfillment(of: [cancelling], timeout: 3)
    store.retryAuth()
    try await waitForBusinessResult(watching: store.authorization.value, in: store.stateStore) {
      store.phase == .pending && store.verificationCode == "code-2"
    }
    cleanup.open()
    store.cancelAuth()
    second.open()
    await store.authorization.close().value
    XCTAssertNil(store.browserURL)
    XCTAssertNil(store.verificationCode)
    XCTAssertEqual(cancelled.withLock { $0 }, ["flow-1", "flow-2"])
  }

  func testSwitchAndDisconnectUseConcreteAccountEvenWithNewConnectionsDisabled() async throws {
    let first = ModelHTTPFixtures.accountID
    let other = "97000000-0000-4000-8000-000000000004"
    let accountPath = "/api/me/model-provider-accounts/\(other)"
    let switched = Mutex(false)
    let removed = Mutex(false)
    let http = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/me/model-providers"):
        let active = switched.withLock { $0 }
        let standby =
          removed.withLock { $0 }
          ? ""
          : """
          ,{"id":"\(other)","type":"grok","isActive":\(active),"needsReconnect":false}
          """
        return .init(
          body: """
            {"modelProviders":[{"id":"\(first)","type":"grok","isActive":\(!active),
               "needsReconnect":false}\(standby)]}
            """)
      case ("PUT", accountPath + "/active"):
        switched.withLock { $0 = true }
        return .init(status: 204, body: "")
      case ("DELETE", accountPath):
        removed.withLock { $0 = true }
        switched.withLock { $0 = false }
        return .init(status: 204, body: "")
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let models = ChatModelStore(client: http.client, didFail: { XCTFail("\($0)") })
    defer { models.close() }
    await models.load()
    let store = models.subscriptions
    let accounts = try await store.readAccounts(force: true)
    let standby = try XCTUnwrap(accounts.first { $0.isActive == false })
    await store.activate(standby)
    XCTAssertEqual(store.accounts.first { $0.isActive == true }?.id, other)
    await store.disconnect(standby)
    XCTAssertEqual(store.accounts.map(\.id), [first])
    XCTAssertEqual(store.accounts.first?.isActive, true)
  }

  func testLeavingTheWorkspaceCancelsALateDeviceSessionWithoutRestoringTheCode() async {
    let path = Self.sessions
    let started = expectation(description: "The sign-in request reached the provider")
    let cancelled = expectation(description: "The late sign-in was cancelled")
    let response = HTTPResponseGate()
    defer { response.open() }
    let http = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/feature-switches/enabled"):
        return .init(body: #"{"enabled":["subscriptionLinkingEntry","_grokSubscription"]}"#)
      case ("POST", path):
        started.fulfill()
        await response.wait()
        return .init(
          body: """
            {"sessionToken":"late","browserUrl":"https://auth.example.invalid",
             "verificationCode":"old-code","expiresIn":60,"interval":3}
            """)
      case ("POST", path + "/cancel"):
        let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
        XCTAssertEqual(body, ["sessionToken": "late"])
        cancelled.fulfill()
        return .init(body: #"{"status":"cancelled"}"#)
      default: return try ModelHTTPFixtures.response(request)
      }
    }
    let models = ChatModelStore(client: http.client, didFail: { XCTFail("\($0)") })
    await models.load()
    let store = models.subscriptions
    await store.refresh(force: true)
    XCTAssertFalse(store.accounts.isEmpty)
    store.start(type: .grok)
    await fulfillment(of: [started], timeout: 3)
    models.close()
    response.open()
    await fulfillment(of: [cancelled], timeout: 3)
    XCTAssertEqual(store.phase, .idle)
    XCTAssertNil(store.verificationCode)
    XCTAssertTrue(store.accounts.isEmpty)
  }
}

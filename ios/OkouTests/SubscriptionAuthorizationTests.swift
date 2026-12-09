import ChatData
import ChatDataTestSupport
import Foundation
import Observation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class SubscriptionAuthorizationTests: XCTestCase {
  func testUsageResetRetriesOneIdempotencyKeyAfterAnUncertainResponse() async throws {
    let keys = Mutex<[String]>([])
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST",
        request.url?.path
          == "/api/me/model-provider-accounts/\(ModelHTTPFixtures.accountID)/subscription-reset"
      {
        let key = try XCTUnwrap(authBody(request)["idempotencyKey"])
        let count = keys.withLock {
          $0.append(key)
          return $0.count
        }
        return count == 1
          ? ChatHTTPResponse(status: 503, body: "{\"error\":{\"message\":\"Connection lost\"}}")
          : ChatHTTPResponse(body: "{\"outcome\":\"alreadyRedeemed\"}")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer { store.close() }
    await store.refresh()
    let account = try XCTUnwrap(store.accounts.first)
    await store.reset(account)
    XCTAssertNotNil(store.error)
    await store.reset(account)
    XCTAssertNil(store.error)
    XCTAssertEqual(keys.withLock { $0.count }, 2)
    XCTAssertEqual(Set(keys.withLock { $0 }).count, 1)
  }

  func testReconnectDoesNotUseACachedAccountWhenItsRequiredRefreshFails() async throws {
    let failing = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET", request.url?.path == "/api/me/3rd-party-subscriptions"
      else { throw URLError(.unsupportedURL) }
      if failing.withLock({ $0 }) {
        return ChatHTTPResponse(
          status: 503, body: "{\"error\":{\"message\":\"Accounts unavailable\"}}")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer { store.close() }
    await store.refresh()
    XCTAssertEqual(store.accounts.first?.id, ModelHTTPFixtures.accountID)
    failing.withLock { $0 = true }
    let started = await store.reconnect(type: .codex)
    XCTAssertFalse(started)
    XCTAssertNotNil(store.error)
    XCTAssertNil(store.authType)
    XCTAssertEqual(store.phase, .idle)
  }

  func testConnectionRefreshesModelsBeforeQuotaAndSurvivesAuthorizationDismissal() async throws {
    let quotaGate = ModelResponseGate()
    let quotaStarted = expectation(description: "Quota is still loading after model refresh")
    let linked = Mutex(false)
    let sessionsPath = "/api/model-providers/claude-code/device-auth/sessions"
    let fixture = ChatHTTPFixture { request in
      switch (request.httpMethod, request.url?.path) {
      case ("POST", sessionsPath):
        return authSession(code: false)
      case ("POST", sessionsPath + "/complete"):
        linked.withLock { $0 = true }
        return ChatHTTPResponse(body: "{\"status\":\"complete\"}")
      case ("GET", "/api/me/3rd-party-subscriptions"):
        quotaStarted.fulfill()
        await quotaGate.wait()
        return ChatHTTPResponse(body: ModelHTTPFixtures.subscriptions)
      default:
        var response = try ModelHTTPFixtures.response(request)
        if request.url?.path == "/api/v2/models", linked.withLock({ $0 }) {
          response.body = response.body.replacingOccurrences(
            of: "\"selectedModel\":\"codex-model\"", with: "\"selectedModel\":\"claude-model\"")
        }
        return response
      }
    }
    let resource = ChatModelStore(
      client: fixture.client, webURL: fixture.baseURL, didFail: { _ in })
    defer {
      quotaGate.open()
      resource.close()
    }
    await resource.refresh()
    let store = resource.subscriptions
    store.start(type: .claude)
    try await waitForAuthorization(store, phase: .pending)
    store.authorizationCode = "example-code"
    let completion = Task { await store.submitClaudeCode() }
    addTeardownBlock { @MainActor in
      resource.close()
      completion.cancel()
      quotaGate.open()
      await completion.value
    }
    await fulfillment(of: [quotaStarted], timeout: 3)
    XCTAssertEqual(resource.configuration?.defaultSelection.model, "claude-model")
    XCTAssertTrue(store.accounts.isEmpty)
    store.cancelAuth()
    completion.cancel()
    quotaGate.open()
    await completion.value
    XCTAssertEqual(store.phase, .idle)
    XCTAssertEqual(store.accounts.first?.id, ModelHTTPFixtures.accountID)
    XCTAssertEqual(store.authorizationCode, "")
  }

  func testCodexPollsWithSessionTokenAndRefreshesAfterSuccess() async throws {
    let scheduled = expectation(description: "Codex poll scheduled")
    let clock = SubscriptionAuthorizationClock(didSchedule: { scheduled.fulfill() })
    let completed = expectation(description: "Codex token completion")
    let sessionsPath = "/api/model-providers/codex/device-auth/sessions"
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      if request.httpMethod == "POST", path == sessionsPath { return authSession(code: true) }
      if request.httpMethod == "POST", path == sessionsPath + "/complete" {
        XCTAssertEqual(try authBody(request)["sessionToken"], "synthetic-session-token")
        XCTAssertNil(try authBody(request)["authorizationCode"])
        completed.fulfill()
        return ChatHTTPResponse(body: "{\"status\":\"complete\"}")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let store = PersonalSubscriptionStore(
      client: fixture.client, authNow: { clock.now }, authSleep: clock.sleep, didFail: { _ in })
    defer { store.close() }
    store.start(type: .codex)
    try await waitForAuthorization(store, phase: .pending)
    XCTAssertEqual(store.verificationCode, "EXAMPLE-CODE")
    await fulfillment(of: [scheduled], timeout: 3)
    clock.advance(by: .seconds(1))
    await fulfillment(of: [completed], timeout: 3)
    try await waitForAuthorization(store, phase: .complete, requiresAccounts: true)
    XCTAssertNil(store.browserURL)
    XCTAssertNil(store.verificationCode)
    XCTAssertEqual(store.authorizationCode, "")
  }

  func testClaudeRequiresCodeAndKeepsReconnectAccountIdentity() async throws {
    let started = Mutex<[String: String]>([:])
    let submitted = Mutex<[String: String]>([:])
    let sessionsPath = "/api/model-providers/claude-code/device-auth/sessions"
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST", request.url?.path == sessionsPath {
        started.withLock { $0 = (try? authBody(request)) ?? [:] }
        return authSession(code: false)
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/complete" {
        submitted.withLock { $0 = (try? authBody(request)) ?? [:] }
        return ChatHTTPResponse(body: "{\"status\":\"complete\"}")
      }
      return try ModelHTTPFixtures.response(request)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer { store.close() }
    store.start(type: .claude, accountID: ModelHTTPFixtures.accountID)
    try await waitForAuthorization(store, phase: .pending)
    XCTAssertNil(store.verificationCode)
    await store.submitClaudeCode()
    XCTAssertTrue(submitted.withLock { $0.isEmpty })
    store.authorizationCode = " example-authorization-code "
    await store.submitClaudeCode()
    XCTAssertEqual(store.phase, .complete)
    XCTAssertEqual(started.withLock { $0["mode"] }, "reconnect")
    XCTAssertEqual(started.withLock { $0["modelProviderId"] }, ModelHTTPFixtures.accountID)
    XCTAssertEqual(submitted.withLock { $0["authorizationCode"] }, "example-authorization-code")
    XCTAssertEqual(store.authorizationCode, "")
  }

  func testClosingDuringStartCancelsLateSessionWithoutPublishingIt() async throws {
    let gate = ModelResponseGate()
    let began = expectation(description: "Authorization start")
    let cancelled = expectation(description: "Late session cancelled")
    let sessionsPath = "/api/model-providers/codex/device-auth/sessions"
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST", request.url?.path == sessionsPath {
        began.fulfill()
        await gate.wait()
        return authSession(code: true)
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/cancel" {
        XCTAssertEqual(try authBody(request)["sessionToken"], "synthetic-session-token")
        cancelled.fulfill()
        return ChatHTTPResponse(body: "{\"status\":\"cancelled\"}")
      }
      throw URLError(.unsupportedURL)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    store.start(type: .codex)
    await fulfillment(of: [began], timeout: 3)
    store.close()
    gate.open()
    await fulfillment(of: [cancelled], timeout: 3)
    XCTAssertEqual(store.phase, .idle)
    XCTAssertNil(store.browserURL)
    XCTAssertNil(store.authType)
    XCTAssertTrue(store.accounts.isEmpty)
  }

  func testCloseDrainsReplacedAuthorizationStartsAndCancelsBothLateSessions() async throws {
    let first = ModelResponseGate()
    let second = ModelResponseGate()
    let firstStarted = expectation(description: "First authorization start")
    let secondStarted = expectation(description: "Replacement authorization start")
    let starts = Mutex(0)
    let cancellations = Mutex<Set<String>>([])
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "POST" else { throw URLError(.unsupportedURL) }
      let path = request.url?.path
      if path == "/api/model-providers/codex/device-auth/sessions"
        || path == "/api/model-providers/claude-code/device-auth/sessions"
      {
        let attempt = try starts.withLock { count in
          let attempt = count + 1
          let provider = attempt == 1 ? "codex" : "claude-code"
          guard attempt <= 2, path == "/api/model-providers/\(provider)/device-auth/sessions" else {
            throw URLError(.unsupportedURL)
          }
          count = attempt
          return attempt
        }
        if attempt == 1 {
          firstStarted.fulfill()
          await first.wait()
        } else {
          secondStarted.fulfill()
          await second.wait()
        }
        return authSession(code: true, token: "late-session-\(attempt)")
      }
      if path == "/api/model-providers/codex/device-auth/sessions/cancel"
        || path == "/api/model-providers/claude-code/device-auth/sessions/cancel"
      {
        let token = try XCTUnwrap(authBody(request)["sessionToken"])
        let provider = token == "late-session-1" ? "codex" : "claude-code"
        guard ["late-session-1", "late-session-2"].contains(token),
          path == "/api/model-providers/\(provider)/device-auth/sessions/cancel"
        else { throw URLError(.unsupportedURL) }
        cancellations.withLock { _ = $0.insert(token) }
        return ChatHTTPResponse(body: "{\"status\":\"cancelled\"}")
      }
      throw URLError(.unsupportedURL)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer {
      first.open()
      second.open()
      store.close()
    }
    store.start(type: .codex)
    await fulfillment(of: [firstStarted], timeout: 3)
    store.start(type: .claude)
    await fulfillment(of: [secondStarted], timeout: 3)
    let completion = store.authorization.close()
    store.close()
    first.open()
    second.open()
    await completion.value
    XCTAssertEqual(cancellations.withLock { $0 }, ["late-session-1", "late-session-2"])
    XCTAssertEqual(store.phase, .idle)
    XCTAssertNil(store.browserURL)
    XCTAssertNil(store.authType)
  }

  func testCloseCompletionIncludesPendingRemoteSessionCancellation() async throws {
    let scheduled = expectation(description: "Authorization session is pending")
    let clock = SubscriptionAuthorizationClock(didSchedule: { scheduled.fulfill() })
    let cancelling = expectation(description: "Remote cancellation is in flight")
    let response = ModelResponseGate()
    let cancelled = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "POST" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/model-providers/claude-code/device-auth/sessions":
        return authSession(code: false)
      case "/api/model-providers/claude-code/device-auth/sessions/cancel":
        guard try authBody(request)["sessionToken"] == "synthetic-session-token" else {
          throw URLError(.unsupportedURL)
        }
        cancelling.fulfill()
        await response.wait()
        cancelled.withLock { $0 = true }
        return ChatHTTPResponse(body: "{\"status\":\"cancelled\"}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let store = PersonalSubscriptionStore(
      client: fixture.client, authNow: { clock.now }, authSleep: clock.sleep, didFail: { _ in })
    defer {
      response.open()
      store.close()
    }
    store.start(type: .claude)
    await fulfillment(of: [scheduled], timeout: 3)
    let completion = store.authorization.close()
    store.close()
    await fulfillment(of: [cancelling], timeout: 3)
    response.open()
    await completion.value
    XCTAssertTrue(cancelled.withLock { $0 })
    XCTAssertEqual(store.phase, .idle)
    XCTAssertNil(store.authType)
  }

  func testFailedClaudeCodeCanRetryAndCancelClearsAllTransientState() async throws {
    let cancelled = expectation(description: "Cancel pending Claude session")
    let sessionsPath = "/api/model-providers/claude-code/device-auth/sessions"
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST", request.url?.path == sessionsPath {
        return authSession(code: false)
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/complete" {
        return ChatHTTPResponse(status: 400, body: "{\"error\":{\"message\":\"Invalid code\"}}")
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/cancel" {
        cancelled.fulfill()
        return ChatHTTPResponse(body: "{\"status\":\"cancelled\"}")
      }
      throw URLError(.unsupportedURL)
    }
    let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
    defer { store.close() }
    store.start(type: .claude)
    try await waitForAuthorization(store, phase: .pending)
    store.authorizationCode = "invalid-example"
    await store.submitClaudeCode()
    XCTAssertEqual(store.phase, .pending)
    XCTAssertNotNil(store.authError)
    XCTAssertEqual(store.authorizationCode, "")
    store.cancelAuth()
    await fulfillment(of: [cancelled], timeout: 3)
    XCTAssertEqual(store.phase, .idle)
    XCTAssertNil(store.authError)
    XCTAssertNil(store.expiresAt)
    store.close()
  }

  func testLateClaudeCompletionCannotOverrideExpiry() async throws {
    let scheduled = expectation(description: "Claude expiry scheduled")
    let clock = SubscriptionAuthorizationClock(didSchedule: { scheduled.fulfill() })
    let completionGate = ModelResponseGate()
    let completing = expectation(description: "Claude completion in flight")
    let cancelled = expectation(description: "Expired session cancelled")
    let sessionsPath = "/api/model-providers/claude-code/device-auth/sessions"
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST", request.url?.path == sessionsPath {
        return authSession(code: false, expires: 1)
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/complete" {
        completing.fulfill()
        await completionGate.wait()
        return ChatHTTPResponse(body: "{\"status\":\"complete\"}")
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/cancel" {
        cancelled.fulfill()
        return ChatHTTPResponse(body: "{\"status\":\"cancelled\"}")
      }
      throw URLError(.unsupportedURL)
    }
    let store = PersonalSubscriptionStore(
      client: fixture.client, authNow: { clock.now }, authSleep: clock.sleep, didFail: { _ in })
    defer {
      store.close()
      completionGate.open()
    }
    store.start(type: .claude)
    try await waitForAuthorization(store, phase: .pending)
    store.authorizationCode = "example-code"
    let completion = Task { await store.submitClaudeCode() }
    addTeardownBlock { @MainActor in
      store.close()
      completion.cancel()
      completionGate.open()
      await completion.value
    }
    await fulfillment(of: [completing, scheduled], timeout: 3)
    clock.advance(by: .seconds(1))
    await fulfillment(of: [cancelled], timeout: 3)
    completionGate.open()
    await completion.value
    XCTAssertEqual(store.phase, .expired)
    XCTAssertNil(store.browserURL)
    XCTAssertTrue(store.accounts.isEmpty)
  }

  func testExpiredSessionCancelsAndRetainsReconnectTargetForRetry() async throws {
    let scheduled = expectation(description: "Reconnect expiry scheduled")
    let retried = expectation(description: "The reconnect retry has a new pending session")
    let sessions = Mutex<[[String: String]]>([])
    let clock = SubscriptionAuthorizationClock(didSchedule: {
      if sessions.withLock({ $0.count }) == 1 { scheduled.fulfill() } else { retried.fulfill() }
    })
    let expired = expectation(description: "Expired session cancelled")
    let closed = expectation(description: "The retried session is cancelled during cleanup")
    let sessionsPath = "/api/model-providers/claude-code/device-auth/sessions"
    let fixture = ChatHTTPFixture { request in
      if request.httpMethod == "POST", request.url?.path == sessionsPath {
        let body = try authBody(request)
        let count = sessions.withLock {
          $0.append(body)
          return $0.count
        }
        return authSession(code: false, expires: 1, token: "reconnect-session-\(count)")
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/cancel" {
        switch try authBody(request)["sessionToken"] {
        case "reconnect-session-1": expired.fulfill()
        case "reconnect-session-2": closed.fulfill()
        default: XCTFail("Only the two owned reconnect sessions can be cancelled")
        }
        return ChatHTTPResponse(body: "{\"status\":\"cancelled\"}")
      }
      throw URLError(.unsupportedURL)
    }
    let store = PersonalSubscriptionStore(
      client: fixture.client, authNow: { clock.now }, authSleep: clock.sleep, didFail: { _ in })
    defer { store.close() }
    store.start(type: .claude, accountID: ModelHTTPFixtures.accountID)
    await fulfillment(of: [scheduled], timeout: 3)
    clock.advance(by: .seconds(1))
    await fulfillment(of: [expired], timeout: 3)
    XCTAssertEqual(store.phase, .expired)
    XCTAssertNil(store.expiresAt)
    XCTAssertNil(store.browserURL)
    store.retryAuth()
    await fulfillment(of: [retried], timeout: 3)
    XCTAssertEqual(store.phase, .pending)
    let requests = sessions.withLock { $0 }
    XCTAssertEqual(requests.count, 2)
    XCTAssertTrue(requests.allSatisfy { $0["mode"] == "reconnect" })
    XCTAssertTrue(requests.allSatisfy { $0["modelProviderId"] == ModelHTTPFixtures.accountID })
    store.close()
    await fulfillment(of: [closed], timeout: 3)
  }
  private func waitForAuthorization(
    _ store: PersonalSubscriptionStore, phase: PersonalSubscriptionAuthorization.Phase,
    requiresAccounts: Bool = false
  ) async throws {
    let succeeded: @MainActor () -> Bool = {
      store.authorization.current.phase == phase && (!requiresAccounts || !store.accounts.isEmpty)
    }
    if succeeded() { return }
    let ready = expectation(description: "The public authorization result is \(phase)")
    var observed = false
    let notify: @MainActor () -> Void = {
      if !observed, succeeded() {
        observed = true
        ready.fulfill()
      }
    }
    let subscription = try store.stateStore.watch(store.authorization.value) { notify() }
    defer {
      do { try subscription.cancel() } catch { XCTFail("Authorization observer cleanup: \(error)") }
    }
    // Confirmed accounts are graph state; watching them must not start a quota request.
    let accounts = try store.resources.store.watch(store.resources.confirmed) { notify() }
    defer {
      do { try accounts.cancel() } catch { XCTFail("Account observer cleanup: \(error)") }
    }
    notify()
    await fulfillment(of: [ready], timeout: 3)
    _ = try XCTUnwrap(succeeded() ? true : nil)
  }

}

private final class SubscriptionAuthorizationClock: Sendable {
  private struct Sleeper: Sendable {
    let deadline: Date
    let continuation: AsyncStream<Void>.Continuation
  }
  private struct State: Sendable {
    var now = Date(timeIntervalSince1970: 1_800_000_000)
    var sleepers: [UUID: Sleeper] = [:]
  }
  private let state = Mutex(State())
  private let didSchedule: @Sendable () -> Void

  init(didSchedule: @escaping @Sendable () -> Void) {
    self.didSchedule = didSchedule
  }

  var now: Date { state.withLock { $0.now } }

  func sleep(_ duration: Duration) async throws {
    try Task.checkCancellation()
    let id = UUID()
    let tick = AsyncStream<Void>.makeStream()
    state.withLock { value in
      value.sleepers[id] = Sleeper(
        deadline: value.now.addingTimeInterval(seconds(duration)), continuation: tick.continuation)
    }
    defer {
      _ = state.withLock { $0.sleepers.removeValue(forKey: id) }
      tick.continuation.finish()
    }
    didSchedule()
    for await _ in tick.stream {}
    try Task.checkCancellation()
  }

  func advance(by duration: Duration) {
    let ready = state.withLock { value in
      value.now.addTimeInterval(seconds(duration))
      let ready = value.sleepers.filter { $0.value.deadline <= value.now }
      for id in ready.keys { value.sleepers.removeValue(forKey: id) }
      return ready.values.map(\.continuation)
    }
    for continuation in ready { continuation.finish() }
  }

  private func seconds(_ duration: Duration) -> TimeInterval {
    let components = duration.components
    return Double(components.seconds) + Double(components.attoseconds) / 1e18
  }
}

private func authBody(_ request: URLRequest) throws -> [String: String] {
  try XCTUnwrap(JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: String])
}
private func authSession(
  code: Bool, expires: Int = 300, token: String = "synthetic-session-token"
) -> ChatHTTPResponse {
  ChatHTTPResponse(
    body:
      "{\"sessionToken\":\"\(token)\",\"browserUrl\":\"https://auth.example.invalid/authorize\",\"expiresIn\":\(expires),\"interval\":1\(code ? ",\"verificationCode\":\"EXAMPLE-CODE\"" : "")}"
  )
}

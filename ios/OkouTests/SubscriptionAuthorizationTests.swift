import ChatData
import ChatDataTestSupport
import Foundation
import Observation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class SubscriptionAuthorizationTests: XCTestCase {
  func testUsageResetRetriesOnlyTheUnconfirmedStep() async throws {
    enum Failure: CaseIterable { case receipt, readback }
    for failure in Failure.allCases {
      let keys = Mutex<[String]>([])
      let stale = Mutex(false)
      let unavailable = ChatHTTPResponse(
        status: 500, errorCode: "INTERNAL_SERVER_ERROR", message: "Unavailable")
      let fixture = ChatHTTPFixture.api { request in
        let path =
          "/api/me/model-provider-accounts/\(ModelHTTPFixtures.accountID)/subscription-reset"
        if matchesChatRequest(request, method: "POST", path: path) {
          let key = try XCTUnwrap(authBody(request)["idempotencyKey"])
          let attempt = keys.withLock {
            $0.append(key)
            return $0.count
          }
          if failure == .receipt {
            return attempt == 1
              ? unavailable : ChatHTTPResponse(body: #"{"outcome":"alreadyRedeemed"}"#)
          }
          stale.withLock { $0 = true }
          return ChatHTTPResponse(body: #"{"outcome":"reset"}"#)
        }
        if matchesChatRequest(request, method: "GET", path: "/api/me/3rd-party-subscriptions"),
          stale.withLock({ $0 })
        {
          return unavailable
        }
        return try ModelHTTPFixtures.response(request)
      }

      let store = PersonalSubscriptionStore(client: fixture.client, didFail: { _ in })
      defer { store.close() }
      await store.refresh()
      let account = try XCTUnwrap(store.accounts.first)
      let first = await store.reset(account)
      XCTAssertFalse(first)
      XCTAssertNotNil(store.error)
      let key = try XCTUnwrap(keys.withLock { $0.first })
      XCTAssertFalse(key.isEmpty)
      stale.withLock { $0 = false }
      let recovered = await store.reset(account)
      XCTAssertTrue(recovered)
      XCTAssertNil(store.error)
      XCTAssertEqual(store.notice, "Usage reset.")
      XCTAssertEqual(keys.withLock { $0 }, failure == .receipt ? [key, key] : [key])
    }
  }

  func testCodexPollsWithSessionTokenAndRefreshesAfterSuccess() async throws {
    let scheduled = expectation(description: "Codex poll scheduled")
    let clock = SubscriptionAuthorizationClock(didSchedule: { scheduled.fulfill() })
    let completed = expectation(description: "Codex token completion")
    let sessionsPath = "/api/model-providers/codex/device-auth/sessions"
    let fixture = ChatHTTPFixture.api { request in
      let path = request.url!.path
      if request.httpMethod == "POST", path == sessionsPath { return authSession(code: true) }
      if request.httpMethod == "POST", path == sessionsPath + "/complete" {
        XCTAssertEqual(try authBody(request)["sessionToken"], "synthetic-session-token")
        XCTAssertNil(try authBody(request)["authorizationCode"])
        completed.fulfill()
        return completedAuthorization(codex: true)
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
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "POST", request.url?.path == sessionsPath {
        started.withLock { $0 = (try? authBody(request)) ?? [:] }
        return authSession(code: false)
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/complete" {
        submitted.withLock { $0 = (try? authBody(request)) ?? [:] }
        return completedAuthorization(codex: false)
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

  func testCloseDrainsReplacedAuthorizationStartsAndCancelsBothLateSessions() async throws {
    let first = HTTPResponseGate()
    let second = HTTPResponseGate()
    let firstStarted = expectation(description: "First authorization start")
    let secondStarted = expectation(description: "Replacement authorization start")
    let starts = Mutex(0)
    let cancellations = Mutex<Set<String>>([])
    let fixture = ChatHTTPFixture.api { request in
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
        // The replacement start is Claude Code, whose session carries no verification code.
        return authSession(code: attempt == 1, token: "late-session-\(attempt)")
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

  func testLateClaudeCompletionCannotOverrideExpiry() async throws {
    let scheduled = expectation(description: "Claude expiry scheduled")
    let clock = SubscriptionAuthorizationClock(didSchedule: { scheduled.fulfill() })
    let completionGate = HTTPResponseGate()
    let completing = expectation(description: "Claude completion in flight")
    let cancelled = expectation(description: "Expired session cancelled")
    let sessionsPath = "/api/model-providers/claude-code/device-auth/sessions"
    let fixture = ChatHTTPFixture.api { request in
      if request.httpMethod == "POST", request.url?.path == sessionsPath {
        return authSession(code: false, expires: 1)
      }
      if request.httpMethod == "POST", request.url?.path == sessionsPath + "/complete" {
        completing.fulfill()
        await completionGate.wait()
        return completedAuthorization(codex: false)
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
    let fixture = ChatHTTPFixture.api { request in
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
/// The completion response returns the connected personal provider row.
private func completedAuthorization(codex: Bool) -> ChatHTTPResponse {
  let (provider, framework) =
    codex ? ("codex-oauth-token", "codex") : ("claude-code-oauth-token", "claude-code")
  return ChatHTTPResponse(
    body: """
      {"status":"complete","created":false,"provider":{"id":"\(ModelHTTPFixtures.accountID)",\
      "type":"\(provider)","framework":"\(framework)","isActive":true,\
      "accountEmail":"sample@example.invalid","planType":"pro","needsReconnect":false,\
      "lastRefreshErrorCode":null,"createdAt":"2030-10-01T00:00:00Z",\
      "updatedAt":"2030-10-20T00:00:00Z"}}
      """)
}

/// Codex sessions carry a verification code; Claude Code sessions ask for the browser code.
private func authSession(
  code: Bool, expires: Int = 300, token: String = "synthetic-session-token"
) -> ChatHTTPResponse {
  let type = code ? "codex" : "claude-code"
  return ChatHTTPResponse(
    body:
      "{\"sessionToken\":\"\(token)\",\"type\":\"\(type)\",\"status\":\"pending\",\"scope\":\"personal\","
      + "\"browserUrl\":\"https://auth.example.invalid/authorize\",\"expiresIn\":\(expires),\"interval\":1"
      + "\(code ? ",\"verificationCode\":\"EXAMPLE-CODE\"" : "")}"
  )
}

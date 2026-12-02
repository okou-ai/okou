import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

private typealias FixtureData = ConnectorHTTPFixtures

@MainActor
final class ConnectorActionTests: XCTestCase {
  func testNoAuthConnectionVerifiesServerStateAndContinuesWithoutClearingSelection() async throws {
    let linked = Mutex(false)
    let prompts = Mutex<[String]>([])
    let fixture = ChatHTTPFixture { request in
      if request.url!.path == "/api/connectors/slack/no-auth" {
        linked.withLock { $0 = true }
        return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
      }
      if request.url!.path == "/api/chat/events" {
        struct Body: Decodable { let prompt: String }
        let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
        prompts.withLock { $0.append(body.prompt) }
      }
      XCTAssertNotEqual(request.httpMethod, "DELETE")
      return try XCTUnwrap(
        FixtureData.response(
          request, connected: linked.withLock { $0 }))
    }
    let store = store(fixture)
    defer { store.close() }
    let action = try descriptor(fixture, callbackQuery: "I+connected+Slack%2BChat")
    store.activate(action)
    try await waitForBusinessResult(watching: store) { store.active != nil }
    store.submit()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(prompts.withLock { $0 }, ["I connected Slack+Chat"])
    let loaded = try await store.resources.read(action).load()
    let status = try XCTUnwrap(loaded)
    XCTAssertTrue(status.connected)
  }
  func testExactReconnectRejectsASiblingReceiptAndAllowsRetry() async throws {
    let starts = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.url!.path == "/api/connectors/slack/no-auth" {
        starts.withLock { $0 += 1 }
        return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.siblingID)\"}")
      }
      XCTAssertNotEqual(request.url!.path, "/api/chat/events")
      return try XCTUnwrap(FixtureData.response(request))
    }
    let store = store(fixture)
    defer { store.close() }
    store.activate(try descriptor(fixture, reconnect: true))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    store.submit()
    try await waitForBusinessResult(watching: store) { store.attemptFailed }
    XCTAssertTrue(try XCTUnwrap(store.active).canSubmit)
    store.submit()
    try await waitForBusinessResult(watching: store) { store.attemptFailed }
    XCTAssertEqual(starts.withLock { $0 }, 2)
  }
  func testCustomOAuthReconnectWaitsForItsOwnReceiptBeforeContinuing() async throws {
    let accepted = Mutex(false)
    let prompts = Mutex<[String]>([])
    let fixture = ChatHTTPFixture { request in
      let path = request.url!.path
      if path == "/api/custom-connectors/\(FixtureData.customID)/oauth2/start" {
        let id = accepted.withLock { $0 } ? FixtureData.accountID : FixtureData.siblingID
        return ChatHTTPResponse(
          body: """
            {"result":"connected","connectionId":"\(id)"}
            """)
      }
      if path == "/api/chat/events" {
        struct Message: Decodable { let prompt: String }
        let message = try JSONDecoder().decode(Message.self, from: chatRequestBody(request))
        prompts.withLock { $0.append(message.prompt) }
      }
      XCTAssertNotEqual(path, "/api/connector-accounts/connections")
      return try XCTUnwrap(
        FixtureData.response(request, connected: accepted.withLock { $0 }, customMode: "oauth"))
    }
    let store = store(fixture)
    defer { store.close() }
    store.activate(try descriptor(fixture, reconnect: true, custom: true))
    try await waitForBusinessResult(watching: store) { store.attemptFailed }
    XCTAssertTrue(prompts.withLock { $0.isEmpty })
    accepted.withLock { $0 = true }
    store.submit()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(prompts.withLock { $0 }, ["Continue"])
  }

  func testUncertainContinuationRetriesTheSameEventWithoutAnotherReconnect() async throws {
    let starts = Mutex(0)
    let eventIDs = Mutex<[String]>([])
    let fixture = ChatHTTPFixture { request in
      if request.url!.path == "/api/connectors/slack/no-auth" {
        starts.withLock { $0 += 1 }
        return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
      }
      if request.url!.path == "/api/chat/events" {
        struct Body: Decodable { let clientEventId: String }
        let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
        let count = eventIDs.withLock {
          $0.append(body.clientEventId)
          return $0.count
        }
        if count == 1 { throw URLError(.networkConnectionLost) }
      }
      return try XCTUnwrap(FixtureData.response(request))
    }
    let store = store(fixture)
    defer { store.close() }
    store.activate(try descriptor(fixture, reconnect: true))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    store.submit()
    try await waitForBusinessResult(watching: store) { store.attemptFailed }
    XCTAssertTrue(try XCTUnwrap(store.active).canSubmit)
    // Unrelated read demand may evict cached rows, never the uncertain operation's identity.
    for _ in 0..<80 {
      _ = store.resources.read(
        .configuration(
          target: .builtin("slack"), threadID: UUID().uuidString))
    }
    store.submit()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(starts.withLock { $0 }, 1)
    XCTAssertEqual(eventIDs.withLock { Set($0).count }, 1)
    XCTAssertEqual(eventIDs.withLock { $0.count }, 2)
  }
  func testMemberApprovalSelectsTheAccountBeforeContinuing() async throws {
    let selected = Mutex(false)
    let callbacks = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.url!.path
        == "/api/chat-threads/\(FixtureData.threadID)/member-connector-account-approval"
      {
        XCTAssertEqual(request.httpMethod, "POST")
        let body = try JSONDecoder().decode(
          ChatConnectorSelection.self, from: chatRequestBody(request))
        XCTAssertEqual(body.target, .builtin("slack"))
        XCTAssertEqual(body.connectionId, FixtureData.accountID)
        selected.withLock { $0 = true }
        return ChatHTTPResponse(
          body: try XCTUnwrap(String(data: JSONEncoder().encode(body), encoding: .utf8)))
      }
      if request.url!.path.hasSuffix("/connector-access") {
        return ChatHTTPResponse(
          body: FixtureData.access(
            currentID: selected.withLock { $0 } ? FixtureData.accountID : nil))
      }
      if request.url!.path == "/api/chat/events" {
        XCTAssertTrue(selected.withLock { $0 })
        callbacks.withLock { $0 += 1 }
      }
      return try XCTUnwrap(FixtureData.response(request))
    }
    let store = store(fixture)
    defer { store.close() }
    let actionURL =
      "/connectors/accounts/\(FixtureData.accountID)/member-approval?kind=builtin&connectorSlug=slack&threadId=\(FixtureData.threadID)&callbackPrompt=Continue"
    let action = try XCTUnwrap(
      ChatConnectorAction.parse(
        actionURL + "&requestId=\(FixtureData.attemptID)",
        webURL: fixture.baseURL, threadID: FixtureData.threadID))
    store.activate(action)
    try await waitForBusinessResult(watching: store) { store.active != nil }
    store.submit()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(callbacks.withLock { $0 }, 1)
    let loaded = try await store.resources.read(action).load()
    let status = try XCTUnwrap(loaded)
    XCTAssertTrue(status.selected)
    selected.withLock { $0 = false }
    let fresh = try XCTUnwrap(
      ChatConnectorAction.parse(
        actionURL + "&requestId=\(FixtureData.siblingID)", webURL: fixture.baseURL,
        threadID: FixtureData.threadID))
    let latest = try await store.resources.read(fresh).load()
    XCTAssertFalse(try XCTUnwrap(latest).selected)
  }

}

@MainActor
final class ConnectorAuthorizationSessionTests: XCTestCase {
  func testOAuthConnectStartsImmediatelyAndCancellationCanRestartFromTheEntry() async throws {
    let scheduled = (1...2).map { expectation(description: "OAuth attempt \($0) is waiting") }
    let sleeps = Mutex(0)
    let clock = ConnectorPollingClock(didSchedule: { _ in
      let index = sleeps.withLock { value in
        defer { value += 1 }
        return value
      }
      guard scheduled.indices.contains(index) else { return XCTFail("Unexpected poll") }
      scheduled[index].fulfill()
    })
    let starts = Mutex(0)
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.url!.path == "/api/connectors/slack/oauth/start" {
        let index = starts.withLock { value in
          value += 1
          return value
        }
        let id = index == 1 ? FixtureData.attemptID : FixtureData.siblingID
        return ChatHTTPResponse(
          body:
            "{\"authorizationUrl\":\"https://auth.example.invalid/start?attempt=\(index)\",\"oauthAttemptId\":\"\(id)\"}"
        )
      }
      if request.url!.path.contains("oauth-completions") {
        reads.withLock { $0 += 1 }
        return ChatHTTPResponse(status: 404, body: "{\"error\":{\"message\":\"Pending\"}}")
      }
      XCTAssertNotEqual(request.url!.path, "/api/chat/events")
      return try XCTUnwrap(
        FixtureData.response(request, connected: false, grantKind: "auth-code"))
    }
    let store = store(fixture, pollSleep: clock.sleep)
    defer { store.close() }
    let action = try descriptor(fixture)
    store.activate(action)
    await fulfillment(of: [scheduled[0]], timeout: 3)
    let firstBrowser = try XCTUnwrap(store.active?.browserURL)
    XCTAssertEqual(reads.withLock { $0 }, 0)
    store.browserDismissed()
    clock.advance(.seconds(2))
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(reads.withLock { $0 }, 1)
    store.activate(action)
    await fulfillment(of: [scheduled[1]], timeout: 3)
    XCTAssertNotEqual(try XCTUnwrap(store.active?.browserURL), firstBrowser)
    XCTAssertEqual(store.active?.session?.oauthAttemptId, FixtureData.siblingID)
    XCTAssertEqual(starts.withLock { $0 }, 2)
  }
  func testClosingScopeBeforeALateStartResponseCannotContinue() async throws {
    for closing in [false, true] {
      let started = expectation(description: "Start request reached the HTTP boundary")
      let responded = expectation(description: "The delayed start handler finished")
      let gate = ModelResponseGate()
      defer { gate.open() }
      let linked = Mutex(false)
      let prompts = Mutex<[String]>([])
      let fixture = ChatHTTPFixture { request in
        if request.url!.path == "/api/connectors/slack/no-auth" {
          started.fulfill()
          await gate.wait()
          defer { responded.fulfill() }
          linked.withLock { $0 = true }
          return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
        }
        if request.url!.path == "/api/chat/events" {
          struct Body: Decodable { let prompt: String }
          let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
          prompts.withLock { $0.append(body.prompt) }
        }
        return try XCTUnwrap(
          FixtureData.response(
            request, connected: linked.withLock { $0 })
        )
      }
      let store = store(fixture)
      defer { store.close() }
      let action = try descriptor(fixture)
      store.activate(action)
      try await waitForBusinessResult(watching: store) { store.active != nil }
      let flow = try XCTUnwrap(store.active)
      store.submit()
      await fulfillment(of: [started], timeout: 3)
      if closing { store.close() }
      gate.open()
      await fulfillment(of: [responded], timeout: 3)
      // Submission clears busy in its terminal defer, including after scope closure.
      try await waitForBusinessResult { !flow.busy }
      XCTAssertNil(store.active)
      if closing {
        do {
          _ = try await store.resources.read(action).load()
          XCTFail("A closed conversation must not start another status read")
        } catch { XCTAssertTrue(error is CancellationError) }
        XCTAssertTrue(prompts.withLock { $0.isEmpty })
      } else {
        XCTAssertEqual(prompts.withLock { $0 }, ["Continue"])
        let loaded = try await store.resources.read(action).load()
        let status = try XCTUnwrap(loaded)
        XCTAssertTrue(status.connected)
      }
    }
  }
  func testExternalCodeKeepsExactAccountAndCanRetryAFailedCode() async throws {
    let linked = Mutex(false)
    let submissions = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.url!.path.hasSuffix("/external-code/sessions") {
        return ChatHTTPResponse(
          body:
            "{\"sessionId\":\"\(FixtureData.attemptID)\",\"sessionToken\":\"synthetic-session\",\"authorizationUrl\":\"https://auth.example.invalid/code\",\"expiresIn\":300}"
        )
      }
      if request.url!.path.hasSuffix("/complete") {
        let count = submissions.withLock {
          $0 += 1
          return $0
        }
        if count == 1 {
          return ChatHTTPResponse(status: 400, body: "{\"error\":{\"message\":\"Invalid code\"}}")
        }
        linked.withLock { $0 = true }
        return ChatHTTPResponse(
          body: "{\"status\":\"complete\",\"connectionId\":\"\(FixtureData.accountID)\"}")
      }
      return try XCTUnwrap(
        FixtureData.response(request, connected: linked.withLock { $0 }, grantKind: "external-code")
      )
    }
    let store = store(fixture)
    defer { store.close() }
    store.activate(try descriptor(fixture, reconnect: true))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    store.submit()
    try await waitForBusinessResult(watching: store) {
      store.active?.isExternalCode == true && store.active?.busy == false
    }
    store.active?.code = "wrong-code"
    store.submit()
    try await waitForBusinessResult(watching: store) { store.attemptFailed }
    store.active?.code = "correct-code"
    store.submit()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(submissions.withLock { $0 }, 2)
  }
  func testOAuthCompletionReceiptVerifiesOwnedAccountBeforeContinuing() async throws {
    let scheduled = expectation(description: "OAuth completion polling was scheduled")
    let clock = ConnectorPollingClock(didSchedule: { _ in scheduled.fulfill() })
    let connected = Mutex(false)
    let callbacks = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.url!.path == "/api/connectors/slack/oauth/start" {
        return ChatHTTPResponse(
          body:
            "{\"authorizationUrl\":\"https://auth.example.invalid/start\",\"oauthAttemptId\":\"\(FixtureData.attemptID)\"}"
        )
      }
      if request.url!.path.contains("oauth-completions") {
        connected.withLock { $0 = true }
        return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
      }
      if request.url!.path == "/api/chat/events" { callbacks.withLock { $0 += 1 } }
      return try XCTUnwrap(
        FixtureData.response(request, connected: connected.withLock { $0 }, grantKind: "auth-code"))
    }
    let store = store(fixture, pollSleep: clock.sleep)
    defer { store.close() }
    let action = try descriptor(fixture)
    store.activate(action)
    await fulfillment(of: [scheduled], timeout: 3)
    let flow = try XCTUnwrap(store.active)
    XCTAssertNotNil(flow.browserURL)
    XCTAssertEqual(callbacks.withLock { $0 }, 0)
    store.authorizationSceneChanged(isActive: false, isBackground: true)
    store.authorizationSceneChanged(isActive: true, isBackground: false)
    clock.advance(.seconds(2))
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(callbacks.withLock { $0 }, 1)
  }

  func testDeviceAuthorizationPollsSessionTokenAndCompletesOnlyAfterServerReadiness() async throws {
    let scheduled = (1...2).map { expectation(description: "Device poll \($0) was scheduled") }
    let sleeps = Mutex(0)
    let clock = ConnectorPollingClock(didSchedule: { duration in
      XCTAssertEqual(duration, .seconds(1))
      let index = sleeps.withLock { value in
        defer { value += 1 }
        return value
      }
      guard scheduled.indices.contains(index) else { return XCTFail("Unexpected device poll") }
      scheduled[index].fulfill()
    })
    let connected = Mutex(false)
    let polls = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.url!.path.hasSuffix("/oauth/device/sessions") {
        return ChatHTTPResponse(
          body:
            "{\"sessionId\":\"\(FixtureData.attemptID)\",\"sessionToken\":\"synthetic-session\",\"userCode\":\"EXAMPLE-CODE\",\"verificationUri\":\"https://auth.example.invalid/device\",\"expiresIn\":300,\"interval\":1}"
        )
      }
      if request.url!.path.hasSuffix("/poll") {
        XCTAssertTrue(
          try XCTUnwrap(String(data: chatRequestBody(request), encoding: .utf8)).contains(
            "synthetic-session"))
        let count = polls.withLock {
          $0 += 1
          return $0
        }
        if count == 1 { return ChatHTTPResponse(body: "{\"status\":\"pending\",\"interval\":1}") }
        connected.withLock { $0 = true }
        return ChatHTTPResponse(
          body: "{\"status\":\"complete\",\"connectionId\":\"\(FixtureData.accountID)\"}")
      }
      return try XCTUnwrap(
        FixtureData.response(
          request, connected: connected.withLock { $0 }, grantKind: "device-auth"))
    }
    let store = store(fixture, pollSleep: clock.sleep)
    defer { store.close() }
    store.activate(try descriptor(fixture))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    store.submit()
    await fulfillment(of: [scheduled[0]], timeout: 3)
    XCTAssertNotNil(store.active?.session)
    XCTAssertEqual(store.active?.session?.userCode, "EXAMPLE-CODE")
    XCTAssertEqual(polls.withLock { $0 }, 0)
    store.browserDismissed()
    clock.advance(.seconds(1))
    await fulfillment(of: [scheduled[1]], timeout: 3)
    XCTAssertEqual(polls.withLock { $0 }, 1)
    XCTAssertNotNil(store.active)
    clock.advance(.seconds(1))
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(polls.withLock { $0 }, 2)
  }
  func testCustomOAuthAndAutomaticDoNotRequestProviderOwnedCredentialFields() async throws {
    for mode in ["oauth", "automatic"] {
      let scheduled =
        mode == "oauth" ? expectation(description: "Custom OAuth polling was scheduled") : nil
      let clock = ConnectorPollingClock(didSchedule: { _ in scheduled?.fulfill() })
      let connected = Mutex(false)
      let callbacks = Mutex(0)
      let fixture = ChatHTTPFixture { request in
        if request.url!.path == "/api/custom-connectors" {
          let fields =
            mode == "oauth"
            ? "[{\"key\":\"access_token\",\"label\":\"Access token\",\"kind\":\"secret\",\"required\":true}]"
            : "[]"
          let custom = FixtureData.custom(mode: mode).replacingOccurrences(
            of: "\"fields\":[]", with: "\"fields\":\(fields)")
          return ChatHTTPResponse(body: "{\"connectors\":[\(custom)]}")
        }
        if request.url!.path.hasSuffix("/oauth2/start") {
          XCTAssertEqual(request.httpMethod, "POST")
          let body = try XCTUnwrap(String(data: chatRequestBody(request), encoding: .utf8))
          XCTAssertFalse(body.contains("access_token"))
          XCTAssertFalse(body.contains("values"))
          if mode == "oauth" {
            return ChatHTTPResponse(
              body:
                "{\"result\":\"authorization\",\"authorizationUrl\":\"https://auth.example.invalid/start\",\"oauthAttemptId\":\"\(FixtureData.attemptID)\"}"
            )
          }
          connected.withLock { $0 = true }
          return ChatHTTPResponse(
            body: "{\"result\":\"connected\",\"connectionId\":\"\(FixtureData.accountID)\"}")
        }
        if request.url!.path.contains("oauth-completions") {
          connected.withLock { $0 = true }
          return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
        }
        XCTAssertFalse(request.url!.path.hasSuffix("/values"))
        if request.url!.path == "/api/chat/events" {
          XCTAssertTrue(connected.withLock { $0 })
          callbacks.withLock { $0 += 1 }
        }
        return try XCTUnwrap(
          FixtureData.response(request, connected: connected.withLock { $0 }, customMode: mode))
      }
      let store = store(fixture, pollSleep: clock.sleep)
      defer { store.close() }
      store.activate(try descriptor(fixture, custom: true))
      try await waitForBusinessResult(watching: store) { store.active != nil }
      XCTAssertTrue(try XCTUnwrap(store.active).canSubmit)
      XCTAssertTrue(try XCTUnwrap(store.active).values.isEmpty)
      store.submit()
      if mode == "oauth" {
        await fulfillment(of: [try XCTUnwrap(scheduled)], timeout: 3)
        XCTAssertEqual(callbacks.withLock { $0 }, 0)
        clock.advance(.seconds(2))
      }
      try await waitForBusinessResult(watching: store) { store.active == nil }
      XCTAssertEqual(callbacks.withLock { $0 }, 1)
    }
  }

  func testDevicePollingHonorsTheUpdatedIntervalAndScopeClosureCancelsItsWait() async throws {
    let firstPoll = expectation(description: "The initial device poll was scheduled")
    let delayedPoll = expectation(description: "The updated device interval was scheduled")
    let cancelled = expectation(description: "Closing the scope cancelled its scheduled poll")
    let clock = ConnectorPollingClock(
      didSchedule: { duration in
        switch duration {
        case .seconds(1): firstPoll.fulfill()
        case .seconds(7): delayedPoll.fulfill()
        default: XCTFail("Unexpected device polling interval")
        }
      },
      didCancel: { duration in
        XCTAssertEqual(duration, .seconds(7))
        cancelled.fulfill()
      })
    let polls = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      if request.url!.path.hasSuffix("/oauth/device/sessions") {
        return ChatHTTPResponse(
          body:
            "{\"sessionId\":\"\(FixtureData.attemptID)\",\"sessionToken\":\"synthetic-session\",\"userCode\":\"EXAMPLE-CODE\",\"verificationUri\":\"https://auth.example.invalid/device\",\"expiresIn\":300,\"interval\":1}"
        )
      }
      if request.url!.path.hasSuffix("/poll") {
        polls.withLock { $0 += 1 }
        return ChatHTTPResponse(body: "{\"status\":\"pending\",\"interval\":7}")
      }
      XCTAssertNotEqual(request.url!.path, "/api/chat/events")
      return try XCTUnwrap(
        FixtureData.response(request, connected: false, grantKind: "device-auth")
      )
    }
    let store = store(fixture, pollSleep: clock.sleep)
    defer { store.close() }
    store.activate(try descriptor(fixture))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    store.submit()
    await fulfillment(of: [firstPoll], timeout: 3)
    XCTAssertEqual(polls.withLock { $0 }, 0)
    clock.advance(.seconds(1))
    await fulfillment(of: [delayedPoll], timeout: 3)
    XCTAssertEqual(polls.withLock { $0 }, 1)
    store.close()
    await fulfillment(of: [cancelled], timeout: 3)
    XCTAssertNil(store.active)
    let action = try descriptor(fixture)
    do {
      _ = try await store.resources.read(action).load()
      XCTFail("A closed conversation must reject future reads")
    } catch { XCTAssertTrue(error is CancellationError) }
    XCTAssertEqual(polls.withLock { $0 }, 1)
  }

}

@MainActor
final class ConnectorStatusReadTests: XCTestCase {

  func testEquivalentActionReadsShareHTTPAndCancellingOneWaiterKeepsTheOtherReadAlive()
    async throws
  {
    let began = expectation(description: "The shared status HTTP began")
    let gate = ModelResponseGate()
    let metadataReads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      XCTAssertEqual(request.httpMethod, "GET")
      if request.url?.path.hasSuffix("/metadata") == true {
        let count = metadataReads.withLock { value in
          value += 1
          return value
        }
        if count == 1 {
          began.fulfill()
          await gate.wait()
          XCTAssertFalse(Task.isCancelled)
        }
      }
      return try XCTUnwrap(FixtureData.response(request))
    }
    let store = store(fixture)
    defer { store.close() }
    let first = try descriptor(fixture)
    let equivalent = try XCTUnwrap(
      ChatConnectorAction.parse(
        "/connectors/SLACK/authorize?callbackPrompt=Another+prompt&threadId=\(FixtureData.threadID)",
        webURL: fixture.baseURL, threadID: FixtureData.threadID))
    let one = Task.immediate { @MainActor in try await store.resources.read(first).load() }
    let two = Task.immediate { @MainActor in try await store.resources.read(equivalent).load() }
    addTeardownBlock { @MainActor in
      one.cancel()
      two.cancel()
      gate.open()
      _ = await one.result
      _ = await two.result
    }
    await fulfillment(of: [began], timeout: 3)
    one.cancel()
    gate.open()
    let status = try await two.value
    XCTAssertTrue(try XCTUnwrap(status).connected)
    guard case .failure(let error) = await one.result else {
      return XCTFail("The cancelled waiter must not publish status")
    }
    XCTAssertTrue(error is CancellationError)
    XCTAssertEqual(metadataReads.withLock { $0 }, 1)
    XCTAssertNil(store.active)
  }

  func testClosingConversationCancelsOriginalStatusHTTPAndRejectsFutureReadDemand() async throws {
    let began = expectation(description: "Original status HTTP began")
    let cancelled = expectation(description: "Original status HTTP was cancelled")
    let gate = ModelResponseGate()
    let metadataReads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      XCTAssertEqual(request.httpMethod, "GET")
      if request.url?.path.hasSuffix("/metadata") == true {
        let count = metadataReads.withLock { value in
          value += 1
          return value
        }
        if count == 1 {
          await withTaskCancellationHandler {
            began.fulfill()
            await gate.wait()
          } onCancel: {
            cancelled.fulfill()
          }
        }
      }
      return try XCTUnwrap(FixtureData.response(request))
    }
    let store = store(fixture)
    defer { store.close() }
    let action = try descriptor(fixture)
    let retired = store.resources.read(action)
    let pending = Task { try await retired.load() }
    addTeardownBlock { @MainActor in
      store.close()
      pending.cancel()
      gate.open()
      _ = await pending.result
    }
    await fulfillment(of: [began], timeout: 3)
    store.close()
    await fulfillment(of: [cancelled], timeout: 3)
    gate.open()
    guard case .failure(let error) = await pending.result else {
      return XCTFail("A retired scope must not return its late HTTP success")
    }
    XCTAssertTrue(error is CancellationError)
    for read in [retired, store.resources.read(action)] {
      do {
        _ = try await read.load()
        XCTFail("Retired reads cannot start future HTTP")
      } catch { XCTAssertTrue(error is CancellationError) }
    }
    let fresh = self.store(fixture)
    defer { fresh.close() }
    let value = try await fresh.resources.read(action).load()
    XCTAssertTrue(try XCTUnwrap(value).connected)
    XCTAssertEqual(metadataReads.withLock { $0 }, 2)
  }

  func testStatusDenialStaysCachedUntilAnExplicitReadRetryAndNeverStartsAuthorization()
    async throws
  {
    for status in [401, 403, 426] {
      let response = Mutex(status)
      let reported = Mutex<[Int]>([])
      let fixture = ChatHTTPFixture { request in
        XCTAssertEqual(request.httpMethod, "GET")
        if request.url?.path.hasSuffix("/metadata") == true, response.withLock({ $0 }) != 200 {
          return ChatHTTPResponse(
            status: response.withLock { $0 },
            body: "{\"error\":{\"message\":\"Access unavailable\"}}")
        }
        return try XCTUnwrap(FixtureData.response(request))
      }
      let store = ConnectorActionStore(
        service: ChatConnectorService(client: fixture.client), graph: makeTestWorkspaceGraph(),
        didContinue: {},
        didFail: { error in
          if let code = (error as? APIClientError)?.statusCode {
            reported.withLock { $0.append(code) }
          }
        })
      defer { store.close() }
      let action = try descriptor(fixture)
      let read = store.resources.read(action)
      await store.refresh(action)
      response.withLock { $0 = 200 }
      do {
        _ = try await read.load()
        XCTFail("Re-observing a denied read must not silently retry")
      } catch { XCTAssertEqual((error as? APIClientError)?.statusCode, status) }
      XCTAssertEqual(reported.withLock { $0 }, [status])
      XCTAssertNil(store.active)
      await store.refresh(action)
      let value = try await read.load()
      XCTAssertTrue(try XCTUnwrap(value).connected)
      XCTAssertNil(store.active)
    }
  }

  func testKnownRefreshOnlyReloadsPreviouslyDemandedConnectorStatus() async throws {
    let response = Mutex(200)
    let metadataReads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      XCTAssertEqual(request.httpMethod, "GET")
      if request.url?.path.hasSuffix("/metadata") == true {
        metadataReads.withLock { $0 += 1 }
        let status = response.withLock { $0 }
        if status != 200 {
          return ChatHTTPResponse(
            status: status, body: "{\"error\":{\"message\":\"Access revoked\"}}")
        }
      }
      return try XCTUnwrap(FixtureData.response(request))
    }
    let store = store(fixture)
    defer { store.close() }
    let action = try descriptor(fixture)
    let read = store.resources.read(action)
    // A measurement row may create this resource before any committed row requests it.
    await store.refreshKnown()
    XCTAssertEqual(metadataReads.withLock { $0 }, 0)
    let loaded = try await read.load()
    XCTAssertTrue(try XCTUnwrap(loaded).connected)
    response.withLock { $0 = 403 }
    await store.refreshKnown()
    do {
      _ = try await read.load()
      XCTFail("A previously demanded read must reflect the refresh's permission denial")
    } catch { XCTAssertEqual((error as? APIClientError)?.statusCode, 403) }
    XCTAssertEqual(metadataReads.withLock { $0 }, 2)
    XCTAssertNil(store.active)
  }

  func testAnInvalidatedOldStatusCannotReplaceANewerDeniedReadOrOpenAuthorization() async throws {
    let began = expectation(description: "The old status HTTP began")
    let gate = ModelResponseGate()
    let response = Mutex(200)
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      XCTAssertEqual(request.httpMethod, "GET")
      if request.url?.path.hasSuffix("/metadata") == true {
        let status = response.withLock { $0 }
        let index = reads.withLock { value in
          value += 1
          return value
        }
        if index == 1 {
          began.fulfill()
          await gate.wait()
        }
        if status != 200 {
          return ChatHTTPResponse(
            status: status, body: "{\"error\":{\"message\":\"Access revoked\"}}")
        }
      }
      return try XCTUnwrap(FixtureData.response(request))
    }
    let store = store(fixture)
    defer { store.close() }
    let action = try descriptor(fixture)
    let read = store.resources.read(action)
    let old = Task { try await read.load() }
    addTeardownBlock { @MainActor in
      old.cancel()
      gate.open()
      _ = await old.result
    }
    await fulfillment(of: [began], timeout: 3)
    response.withLock { $0 = 403 }
    read.invalidate()
    do {
      _ = try await read.load()
      XCTFail("The replacement read must preserve its permission denial")
    } catch { XCTAssertEqual((error as? APIClientError)?.statusCode, 403) }
    gate.open()
    guard case .failure(let error) = await old.result else {
      return XCTFail("An old success cannot replace the current denied status")
    }
    XCTAssertEqual((error as? APIClientError)?.statusCode, 403)
    store.activate(action)
    try await waitForBusinessResult(watching: store) { store.activationError != nil }
    XCTAssertNil(store.active)
  }

}

@MainActor
extension XCTestCase {
  fileprivate func descriptor(
    _ fixture: ChatHTTPFixture, reconnect: Bool = false, custom: Bool = false,
    callbackQuery: String = "Continue"
  ) throws -> ChatConnectorAction {
    let path =
      reconnect
      ? "/connectors/\(custom ? "custom:" + FixtureData.customID : "slack")/reconnect/\(FixtureData.accountID)"
      : "/connectors/\(custom ? "_internal" : "slack")/connect"
    return try XCTUnwrap(
      ChatConnectorAction.parse(
        path
          + "?threadId=\(FixtureData.threadID)&callbackPrompt=\(callbackQuery)",
        webURL: fixture.baseURL, threadID: FixtureData.threadID))
  }
  fileprivate func store(
    _ fixture: ChatHTTPFixture,
    pollSleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    }
  ) -> ConnectorActionStore {
    let sync = ChatSync(client: fixture.client)
    let commands = ChatCommands(client: fixture.client, sync: sync)
    let thread = ChatThread(
      id: FixtureData.threadID, title: "Connector test",
      selectedModel: nil,
      createdAt: .distantPast, updatedAt: .distantPast, sortAt: .distantPast, pinnedAt: nil,
      pinOrder: nil, modelSettings: [:], serviceTier: nil, indicator: nil)
    return ConnectorActionStore(
      service: commands.connectorActions, graph: makeTestWorkspaceGraph(),
      commands: commands, thread: thread, didContinue: {},
      didFail: { _ in }, pollSleep: pollSleep)
  }
}

extension ConnectorActionStore {
  fileprivate var attemptFailed: Bool { active?.error != nil && active?.busy == false }
}

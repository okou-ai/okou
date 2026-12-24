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
  func testManualSetupKeepsBothRequiredFieldsAndReadableSteps() async throws {
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "GET", path: "/api/connector-catalog/instagram")
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        body: #"""
          {"connector":{"slug":"instagram","label":"Instagram","description":"Publish content",
          "authMethods":[{"id":"api-token","label":"API Token","grantKind":"manual",
          "description":"1. Open the [guide](https://docs.example.invalid/setup#ids).\n2. Choose **Generate token**.",
          "manualFields":[
            {"id":"accessToken","label":"Access Token","required":true,"inputType":"password"},
            {"id":"accountId","label":"Instagram Account ID","required":true,"inputType":"text"}],
          "startOptions":[]}]}}
          """#)
    }
    let store = store(fixture)
    defer { store.close() }
    store.activate(.configuration(target: .builtin("instagram"), threadID: nil))
    try await waitForBusinessResult(watching: store) { store.active != nil }
    let flow = try XCTUnwrap(store.active)
    let help = ConnectorHelpText(source: try XCTUnwrap(flow.method?.description)).content
    XCTAssertEqual(String(help.characters), "1. Open the guide.\n2. Choose Generate token.")
    let guide = try XCTUnwrap(help.range(of: "guide"))
    XCTAssertEqual(help[guide].link?.absoluteString, "https://docs.example.invalid/setup#ids")
    let step = try XCTUnwrap(help.range(of: "Generate token"))
    XCTAssertTrue(help[step].inlinePresentationIntent?.contains(.stronglyEmphasized) == true)
    flow.values["accessToken"] = "example"
    XCTAssertFalse(flow.canSubmit)
    flow.values["accountId"] = "123"
    XCTAssertTrue(flow.canSubmit)
  }

  func testConnectorHelpKeepsNonWebDestinationsAsText() {
    let help = ConnectorHelpText(
      source: "[Local](file:///example) [App](custom://setup) [Account](https://user@docs.invalid)"
    ).content
    XCTAssertEqual(String(help.characters), "Local App Account")
    XCTAssertTrue(help.runs.allSatisfy { $0.link == nil })
  }

  func testExactReconnectRejectsASiblingReceiptAndAllowsRetry() async throws {
    let starts = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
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
  func testUncertainContinuationRetriesTheSameEventWithoutAnotherReconnect() async throws {
    let starts = Mutex(0)
    let eventIDs = Mutex<[String]>([])
    let fixture = ChatHTTPFixture.api { request in
      if request.url!.path == "/api/connectors/slack/no-auth" {
        starts.withLock { $0 += 1 }
        return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
      }
      if request.url!.path == "/api/chat/events" {
        try requireChatEventTarget(request, threadID: FixtureData.threadID)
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
  func testMemberApprovalRequiresFreshConsentAndDoesNotRepeatASubmittedRequest() async throws {
    let allowed = Mutex(true)
    let approvals = Mutex(0)
    let callbacks = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      let method = request.httpMethod
      let path = request.url!.path
      let inputPath = "/api/chat-threads/\(FixtureData.threadID)/inputs"
      if path == "/api/connector-account-access/\(FixtureData.accountID)/approve" {
        guard method == "POST" else { throw URLError(.unsupportedURL) }
        struct Body: Decodable { let target: ChatConnectorTarget }
        let body = try JSONDecoder().decode(Body.self, from: chatRequestBody(request))
        XCTAssertEqual(body.target, .builtin("slack"))
        approvals.withLock { $0 += 1 }
        allowed.withLock { $0 = true }
        return ChatHTTPResponse(
          body: "{\"connectionId\":\"\(FixtureData.accountID)\",\"enabled\":true}")
      }
      if path == "/api/connector-account-access/policies" {
        guard method == "GET" else { throw URLError(.unsupportedURL) }
        let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems
        XCTAssertEqual(query?.first { $0.name == "connectorSlug" }?.value, "slack")
        XCTAssertNil(query?.first { $0.name == "threadId" })
        let enabled = allowed.withLock { $0 }
        return ChatHTTPResponse(
          body: "[{\"connectionId\":\"\(FixtureData.accountID)\",\"enabled\":\(enabled)}]")
      }
      if path == "\(inputPath)/\(FixtureData.attemptID)/status" {
        guard method == "GET" else { throw URLError(.unsupportedURL) }
        let sent = callbacks.withLock { $0 > 0 }
        let input =
          sent
          ? "{\"eventId\":\"\(FixtureData.attemptID)\",\"seqId\":3,\"createdAt\":\"2026-10-20T00:00:00Z\"}"
          : "null"
        return ChatHTTPResponse(
          body: """
            {"threadId":"\(FixtureData.threadID)","eventId":"\(FixtureData.attemptID)","status":"\(sent ? "queued" : "unavailable")","input":\(input),"replacement":null,"runId":null,"terminal":null}
            """)
      }
      if request.url!.path == "/api/chat/events" {
        try requireChatEventTarget(request, threadID: FixtureData.threadID)
        XCTAssertTrue(allowed.withLock { $0 })
        let event = try XCTUnwrap(
          JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
        XCTAssertEqual(event["clientEventId"] as? String, FixtureData.attemptID)
        XCTAssertTrue(
          (event["prompt"] as? String)?.contains("--connection-id \(FixtureData.accountID)") == true
        )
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
    XCTAssertTrue(try XCTUnwrap(store.active).memberAccessAllowed)
    allowed.withLock { $0 = false }
    store.submit()
    try await waitForBusinessResult(watching: store) {
      store.active?.memberAccessAllowed == false && store.active?.busy == false
    }
    XCTAssertEqual(approvals.withLock { $0 }, 0)
    XCTAssertEqual(callbacks.withLock { $0 }, 0)

    store.submit()
    try await waitForBusinessResult(watching: store) { store.active == nil }
    XCTAssertEqual(approvals.withLock { $0 }, 1)
    XCTAssertEqual(callbacks.withLock { $0 }, 1)
    let loaded = try await store.resources.read(action).load()
    let status = try XCTUnwrap(loaded)
    XCTAssertTrue(status.memberAccessAllowed)
    allowed.withLock { $0 = false }
    let reopened = self.store(fixture)
    defer { reopened.close() }
    reopened.activate(action)
    try await waitForBusinessResult(watching: reopened) { reopened.active != nil }
    XCTAssertFalse(try XCTUnwrap(reopened.active).memberAccessAllowed)
    reopened.submit()
    try await waitForBusinessResult(watching: reopened) { reopened.active == nil }
    XCTAssertEqual(approvals.withLock { $0 }, 1)
    XCTAssertEqual(callbacks.withLock { $0 }, 1)
  }
}

@MainActor
final class ConnectorAuthorizationSessionTests: XCTestCase {
  func testClosingScopeBeforeALateStartResponseCannotContinue() async throws {
    for closing in [false, true] {
      let started = expectation(description: "Start request reached the HTTP boundary")
      let responded = expectation(description: "The delayed start handler finished")
      let gate = HTTPResponseGate()
      defer { gate.open() }
      let linked = Mutex(false)
      let prompts = Mutex<[String]>([])
      let fixture = ChatHTTPFixture.api { request in
        if request.url!.path == "/api/connectors/slack/no-auth" {
          started.fulfill()
          await gate.wait()
          defer { responded.fulfill() }
          linked.withLock { $0 = true }
          return ChatHTTPResponse(body: "{\"connectionId\":\"\(FixtureData.accountID)\"}")
        }
        if request.url!.path == "/api/chat/events" {
          try requireChatEventTarget(request, threadID: FixtureData.threadID)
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
    let fixture = ChatHTTPFixture.api { request in
      if try FixtureData.startsSession(
        request, route: "external-code", connectionID: FixtureData.accountID)
      {
        return ChatHTTPResponse(
          body:
            "{\"sessionId\":\"\(FixtureData.attemptID)\",\"sessionToken\":\"synthetic-session\",\"authorizationUrl\":\"https://auth.example.invalid/code\",\"expiresIn\":300}"
        )
      }
      if let code = try FixtureData.externalSessionCode(request) {
        guard ["wrong-code", "correct-code"].contains(code) else { throw URLError(.unsupportedURL) }
        submissions.withLock { $0 += 1 }
        if code == "wrong-code" {
          return ChatHTTPResponse(status: 400, errorCode: "BAD_REQUEST", message: "Invalid code")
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
    let fixture = ChatHTTPFixture.api { request in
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
      if request.url!.path == "/api/chat/events" {
        try requireChatEventTarget(request, threadID: FixtureData.threadID)
        callbacks.withLock { $0 += 1 }
      }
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
    let fixture = ChatHTTPFixture.api { request in
      if try FixtureData.startsSession(request, route: "oauth/device") {
        return ChatHTTPResponse(
          body:
            "{\"sessionId\":\"\(FixtureData.attemptID)\",\"sessionToken\":\"synthetic-session\",\"userCode\":\"EXAMPLE-CODE\",\"verificationUri\":\"https://auth.example.invalid/device\",\"expiresIn\":300,\"interval\":1}"
        )
      }
      if try FixtureData.pollsDeviceSession(request) {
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
}

@MainActor
final class ConnectorStatusReadTests: XCTestCase {
  func testClosingConversationCancelsOriginalStatusHTTPAndRejectsFutureReadDemand() async throws {
    let began = expectation(description: "Original status HTTP began")
    let cancelled = expectation(description: "Original status HTTP was cancelled")
    let gate = HTTPResponseGate()
    let metadataReads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      if request.url?.path == "/api/chat-threads/\(FixtureData.threadID)/metadata" {
        let count = metadataReads.withLock { value in
          value += 1
          return value
        }
        if count == 1 {
          await gate.wait(started: began, cancelled: cancelled)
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
}

extension ConnectorActionStore {
  fileprivate var attemptFailed: Bool { active?.error != nil && active?.busy == false }
}

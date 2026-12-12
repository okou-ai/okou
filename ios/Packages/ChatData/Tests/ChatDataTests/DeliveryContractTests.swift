import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@MainActor
final class DeliveryContractTests: XCTestCase {
  func testCreationUsesAvailablePreferencesAndSendsExplicitNullForAuto() async throws {
    let model = "gpt-5.6-sol"
    struct Choice: Sendable {
      let saved: String
      var available: String? = "available"
      var offered: String? = "priority"
      var requested = "priority"
      var expected: String?
      var tier: String?
    }
    let choices =
      [
        Choice(saved: "null"), Choice(saved: #""auto""#), Choice(saved: #""okou-1.0""#),
        Choice(saved: #""retired""#), Choice(saved: "\"\(model)\"", available: nil),
        Choice(saved: "\"\(model)\"", offered: nil, expected: model),
        Choice(saved: "\"\(model)\"", requested: "unsupported", expected: model)
      ]
      + ["available", "reconnect_required", "plan_restricted"].map {
        Choice(saved: "\"\(model)\"", available: $0, expected: model, tier: "priority")
      }
    for choice in choices {
      let writes = Mutex<[Data]>([])
      let fixture = ChatHTTPFixture.api { request in
        if matchesChatRequest(request, method: "GET", path: "/api/v2/models") {
          let subscriptions =
            choice.available.map {
              [
                SubscriptionRunModel(
                  model: model, providerType: "codex-oauth-token", serviceTier: choice.offered,
                  availability: $0)
              ]
            } ?? []
          return userModelsResponse(
            preference: """
              {"selectedModel":\(choice.saved),"serviceTier":"\(choice.requested)","modelSettings":{"\(model)":{"effort":"high"}}}
              """, subscriptions: subscriptions)
        }
        guard matchesChatRequest(request, method: "POST", path: "/api/chat-threads") else {
          throw URLError(.unsupportedURL)
        }
        let payload = chatRequestBody(request)
        writes.withLock { $0.append(payload) }
        let selection = choice.expected.map { "\"\($0)\"" } ?? "null"
        return ChatHTTPResponse(
          status: 201,
          body: """
            {"id":"\(newThread)","title":null,"createdAt":"\(fixtureDate)","selectedModel":\(selection)}
            """)
      }
      let thread = try await fixture.commands.createThread(clientThreadID: newThread)
      let bodies = writes.withLock { $0 }
      XCTAssertEqual(bodies.count, 1)
      let body = try XCTUnwrap(
        JSONSerialization.jsonObject(with: XCTUnwrap(bodies.first)) as? [String: Any])
      XCTAssertEqual(body["clientThreadId"] as? String, newThread)
      if let selected = choice.expected {
        XCTAssertEqual(body["model"] as? String, selected)
        XCTAssertEqual(body["reasoningEffort"] as? String, "high")
      } else {
        XCTAssertTrue(body["model"] is NSNull, choice.saved)
      }
      XCTAssertEqual(body["serviceTier"] as? String, choice.tier)
      XCTAssertEqual(thread.selectedModel, choice.expected)
      XCTAssertEqual(thread.serviceTier, choice.tier)
    }
  }

  func testLostReceiptRequiresExplicitRetryWithSameIdentityAndNoImplicitOverrides() async throws {
    let sent = Mutex<[Data]>([])
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "POST", path: "/api/chat/events"),
        request.value(forHTTPHeaderField: "Authorization") == "Bearer local-test-session"
      else { throw URLError(.unsupportedURL) }
      let payload = chatRequestBody(request)
      let message = try JSONDecoder().decode(CapturedSend.self, from: payload)
      guard message.threadId == fixtureThread else { throw URLError(.unsupportedURL) }
      let first = sent.withLock {
        $0.append(payload)
        return $0.count == 1
      }
      if first { throw URLError(.networkConnectionLost) }
      return try ChatHTTPResponse(status: 201, json: ["threadId": fixtureThread])
    }
    let commands = fixture.commands
    let prompt = "First 🌷\n  second"
    do {
      _ = try await commands.send(
        thread: sampleThread(), text: "  \(prompt)\t", clientEventID: fixtureRun)
      XCTFail("The lost receipt must remain uncertain")
    } catch ChatError.sendUncertain {}
    XCTAssertEqual(sent.withLock { $0.count }, 1)
    let receipt = try await commands.send(
      thread: sampleThread(), text: prompt, clientEventID: fixtureRun)
    XCTAssertEqual(receipt.clientEventID, fixtureRun)
    XCTAssertEqual(receipt.threadID, fixtureThread)
    let retried = try sent.withLock { $0 }.map {
      try JSONDecoder().decode(CapturedSend.self, from: $0)
    }
    XCTAssertEqual(retried.map(\.clientEventId), [fixtureRun, fixtureRun])
    XCTAssertEqual(retried.map(\.prompt), [prompt, prompt])
    XCTAssertTrue(retried.allSatisfy { !$0.hasComputerAccessOverride && !$0.hasModelOverride })
    _ = try await commands.send(
      thread: sampleThread(), text: "Use this computer",
      computerAccess: ChatComputerAccess(computerUseHostId: fixtureRun))
    let last = try XCTUnwrap(sent.withLock { $0.last })
    let override = try XCTUnwrap(JSONSerialization.jsonObject(with: last) as? [String: Any])
    XCTAssertEqual(override["computerUseHostId"] as? String, fixtureRun)
    XCTAssertEqual(override["cloudBrowserEnabled"] as? Bool, false)
  }
}

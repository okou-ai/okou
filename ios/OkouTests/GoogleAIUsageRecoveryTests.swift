import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class GoogleAIUsageRecoveryTests: XCTestCase {
  func testUsageRecoveryUsesActiveAccount() async throws {
    let fixture = FailureRecoveryFixture(reason: "usage_limit", error: "Usage limit")
    let resetAt = "2030-10-25T00:00:00Z"
    fixture.state.value.withLock {
      $0.model = "gemini-model"
      $0.modelResponses["/api/v2/models"] = ChatHTTPResponse(
        body: """
          {"preference":\(ModelHTTPFixtures.preference),"models":[
          {"id":"auto","name":"Auto","provider":"built-in"},
          {"id":"gemini-model","name":"Gemini Example","provider":"antigravity"}]}
          """)
      $0.accounts = """
        {"subscriptions":[
        {"id":"inactive-google","type":"antigravity","isActive":false,
        "accountEmail":"inactive@example.invalid","needsReconnect":false},
        {"id":"active-google","type":"antigravity","isActive":true,
        "accountEmail":"active@example.invalid","needsReconnect":false,
        "subscriptionUsage":{"fiveHour":{"remainingPercent":80},"weekly":{"remainingPercent":0,"resetAt":"\(resetAt)"}}}]}
        """
    }
    let (conversation, models) = await fixture.conversation()
    defer {
      conversation.close()
      models.close()
    }
    let failure = try XCTUnwrap(conversation.messages.last?.failure)
    let state = await conversation.readFailureState(failure)
    XCTAssertEqual(conversation.modelSelection?.selection.model, "gemini-model")
    XCTAssertEqual(state.recovery.kind, .usage)
    XCTAssertEqual(state.accountLabel, "active@example.invalid")
    let date = try XCTUnwrap(ISO8601DateFormatter().date(from: resetAt))
    let resetTime = date.formatted(date: .abbreviated, time: .shortened)
    XCTAssertEqual(state.resetDetails, ["Resets \(resetTime)"])
    XCTAssertNil(state.resetAccountID)
  }
}

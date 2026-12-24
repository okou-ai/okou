import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@MainActor
final class PersonalSubscriptionsTests: XCTestCase {
  private let accountID = "75000000-0000-4000-8000-000000000001"
  private let secondAccountID = "75000000-0000-4000-8000-000000000002"

  func testOmittedAndEmptyModelWindowsPreserveOverallBehavior() async throws {
    let accounts = try await list([
      subscription(weekly: week70, cached: true),
      subscription(id: secondAccountID, weekly: week70, models: [])
    ])
    XCTAssertEqual(accounts.count, 2)

    let omitted = try XCTUnwrap(accounts.first)
    XCTAssertEqual(omitted.subscriptionUsageCachedAt?.formatted(.iso8601), "2026-10-20T00:00:00Z")
    let empty = try XCTUnwrap(accounts.dropFirst().first)
    XCTAssertNil(empty.subscriptionUsageCachedAt)
    XCTAssertNil(omitted.subscriptionUsage?.modelWindows)
    XCTAssertTrue(omitted.modelUsageWindows.isEmpty)
    XCTAssertEqual(omitted.usageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(omitted.usageWindows.map(\.kind), [.fiveHour, .weekly])
    XCTAssertEqual(omitted.displayUsageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(omitted.limitingUsage?.id, "week")
    XCTAssertEqual(omitted.limitingUsage?.kind, .weekly)
    XCTAssertEqual(omitted.limitingWindow?.remaining, 30)

    XCTAssertEqual(empty.subscriptionUsage?.modelWindows?.isEmpty, true)
    XCTAssertTrue(empty.modelUsageWindows.isEmpty)
    XCTAssertEqual(empty.displayUsageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(empty.limitingUsage?.kind, .weekly)
  }

  func testCodexObservationAndCreditExpiryStayDistinctInSettingsAndResetDetails() async throws {
    let codex = """
      {"id":"\(accountID)","type":"codex-oauth-token","framework":"codex",
       "createdAt":"2026-10-01T00:00:00Z","updatedAt":"2026-10-20T00:00:00Z",
       "needsReconnect":false,"lastRefreshErrorCode":null,
       "subscriptionUsageCachedAt":"2026-10-19T22:10:00Z",
       "subscriptionUsage":{"fiveHour":\(fiveHour),"weekly":null},
       "subscriptionResetSupported":true,"subscriptionResetCredits":3,
       "subscriptionResetCreditsNextExpiresAt":"2026-10-25T00:00:00Z"}
      """
    for account in try await listAndDetail(codex) {
      XCTAssertEqual(account.displayUsageWindows.map(\.kind), [.fiveHour])
      XCTAssertEqual(account.subscriptionUsageCachedAt?.formatted(.iso8601), "2026-10-19T22:10:00Z")
      XCTAssertEqual(account.subscriptionResetCredits, 3)
      XCTAssertEqual(
        account.subscriptionResetCreditsNextExpiresAt?.formatted(.iso8601), "2026-10-25T00:00:00Z")
    }
  }

  func testDecodesModelWindowsAndPreservesDisplayOrderAcrossListAndDetail() async throws {
    let payload = try subscription(
      weekly: week45,
      models: [
        model("fable", "Fable", used: 28, remaining: 72, reset: "2030-10-26T00:00:00Z"),
        model("sonnet", "Sonnet", used: 40)
      ])
    for account in try await listAndDetail(payload) {
      XCTAssertEqual(account.usageWindows.map(\.id), ["fiveHour", "week"])
      XCTAssertEqual(account.modelUsageWindows.map(\.id), ["model:fable", "model:sonnet"])
      XCTAssertEqual(
        account.modelUsageWindows.map(\.kind),
        [.model("Fable"), .model("Sonnet")])
      XCTAssertEqual(
        account.displayUsageWindows.map(\.id),
        ["fiveHour", "week", "model:fable", "model:sonnet"])
      XCTAssertEqual(
        account.displayUsageWindows.map(\.kind),
        [.fiveHour, .weekly, .model("Fable"), .model("Sonnet")])
      let fable = try XCTUnwrap(account.modelUsageWindows.first).window
      let sonnet = try XCTUnwrap(account.modelUsageWindows.last).window
      XCTAssertEqual(fable.remaining, 72)
      XCTAssertEqual(
        fable.resetAt?.formatted(.iso8601),
        "2030-10-26T00:00:00Z")
      XCTAssertEqual(fable.windowSeconds, 604800)
      XCTAssertEqual(sonnet.remaining, 60)
      XCTAssertEqual(
        sonnet.resetAt?.formatted(.iso8601),
        "2030-10-25T00:00:00Z")
    }
  }

  func testExhaustedWeeklyPoolClampsFiveHourAndModelWindows() async throws {
    let accounts = try await list([
      subscription(weekly: exhausted, models: [model("fable", "Fable", used: 28, remaining: 72)]),
      subscription(
        id: secondAccountID, short: "null",
        weekly:
          #"{"usedPercent":100,"remainingPercent":null,"resetAt":"2030-10-25T00:00:00Z","windowSeconds":null}"#,
        models: [model("fable", "Fable", used: 50, remaining: 50, reset: "2030-10-27T00:00:00Z")])
    ])
    XCTAssertEqual(accounts.count, 2)

    let first = try XCTUnwrap(accounts.first)
    let fiveHour = try XCTUnwrap(first.usageWindows.first)
    let firstModel = try XCTUnwrap(first.modelUsageWindows.first)
    XCTAssertEqual(fiveHour.window.usedPercent, 100)
    XCTAssertEqual(fiveHour.window.remainingPercent, 0)
    XCTAssertEqual(fiveHour.window.remaining, 0)
    XCTAssertEqual(fiveHour.window.resetAt?.formatted(.iso8601), "2030-10-25T00:00:00Z")
    XCTAssertEqual(firstModel.window.usedPercent, 100)
    XCTAssertEqual(firstModel.window.remainingPercent, 0)
    XCTAssertEqual(firstModel.window.remaining, 0)
    XCTAssertEqual(firstModel.window.resetAt?.formatted(.iso8601), "2030-10-25T00:00:00Z")

    let secondModel = try XCTUnwrap(accounts.dropFirst().first?.modelUsageWindows.first)
    XCTAssertEqual(secondModel.window.usedPercent, 100)
    XCTAssertEqual(secondModel.window.remainingPercent, 0)
    XCTAssertEqual(secondModel.window.remaining, 0)
    XCTAssertEqual(secondModel.window.resetAt?.formatted(.iso8601), "2030-10-27T00:00:00Z")
  }

  func testExhaustedModelWindowDoesNotAffectOverallLimitingWindow() async throws {
    let accounts = try await list([
      subscription(
        weekly: week45,
        models: [
          model("fable", "Fable", used: 100, remaining: 0, reset: "2030-10-26T00:00:00Z")
        ])
    ])
    let account = try XCTUnwrap(accounts.first)
    XCTAssertEqual(account.usageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(account.limitingUsage?.id, "week")
    XCTAssertEqual(account.limitingUsage?.kind, .weekly)
    XCTAssertEqual(account.limitingWindow?.remaining, 55)
    XCTAssertEqual(account.modelUsageWindows.first?.window.remaining, 0)
    XCTAssertEqual(account.displayUsageWindows.map(\.id), ["fiveHour", "week", "model:fable"])
  }

  func testModelWindowsOnlyAccountExposesDisplayWindowsWithoutOverallLimit() async throws {
    let accounts = try await list([
      subscription(
        short: "null", weekly: "null",
        models: [
          model("fable", "Fable", used: 36, remaining: 64, reset: "2030-10-26T00:00:00Z")
        ])
    ])
    let account = try XCTUnwrap(accounts.first)
    XCTAssertTrue(account.usageWindows.isEmpty)
    XCTAssertNil(account.limitingUsage)
    XCTAssertNil(account.limitingWindow)
    XCTAssertEqual(account.modelUsageWindows.map(\.id), ["model:fable"])
    XCTAssertEqual(account.modelUsageWindows.map(\.kind), [.model("Fable")])
    XCTAssertEqual(account.modelUsageWindows.first?.window.remaining, 64)
    XCTAssertEqual(account.displayUsageWindows.map(\.id), ["model:fable"])
  }

  func testModelWindowsTrimDeduplicateAndSkipInvalidEntries() async throws {
    let accounts = try await list([
      subscription(
        short: "null", weekly: "null",
        models: [
          model("   ", "Blank Key", remaining: 50),
          model("blank-label", " \n ", remaining: 50),
          model("empty", "Empty"),
          model("  fable ", " Fable ", remaining: 72),
          model("fable", "Fable Duplicate", remaining: 10),
          model("reset-only", "Reset Only", reset: "2030-10-28T00:00:00Z")
        ])
    ])
    let account = try XCTUnwrap(accounts.first)
    XCTAssertEqual(account.modelUsageWindows.map(\.id), ["model:fable", "model:reset-only"])
    XCTAssertEqual(
      account.modelUsageWindows.map(\.kind),
      [.model("Fable"), .model("Reset Only")])
    let fable = try XCTUnwrap(account.modelUsageWindows.first).window
    let resetOnly = try XCTUnwrap(account.modelUsageWindows.last).window
    XCTAssertEqual(fable.remaining, 72)
    XCTAssertNil(resetOnly.remaining)
    XCTAssertEqual(
      resetOnly.resetAt?.formatted(.iso8601),
      "2030-10-28T00:00:00Z")
  }

  private let fiveHour =
    #"{"usedPercent":20,"remainingPercent":80,"resetAt":null,"windowSeconds":18000}"#
  private let week70 =
    #"{"usedPercent":70,"remainingPercent":30,"resetAt":null,"windowSeconds":604800}"#
  private let week45 =
    #"{"usedPercent":45,"remainingPercent":55,"resetAt":"2030-10-25T00:00:00Z","windowSeconds":604800}"#
  private let exhausted =
    #"{"usedPercent":100,"remainingPercent":0,"resetAt":"2030-10-25T00:00:00Z","windowSeconds":null}"#

  private func model(
    _ key: String, _ label: String, used: Int? = nil, remaining: Int? = nil, reset: String? = nil
  ) -> [String: Any] {
    [
      "key": key, "label": label, "usedPercent": used as Any? ?? NSNull(),
      "remainingPercent": remaining as Any? ?? NSNull(), "resetAt": reset as Any? ?? NSNull(),
      "windowSeconds": 604800
    ]
  }

  private func subscription(
    id: String? = nil, short: String? = nil, weekly: String,
    models: [[String: Any]]? = nil, cached: Bool = false
  ) throws -> String {
    let windows =
      try models.map { ",\"modelWindows\":" + (try JSONSerialization.string(withJSONObject: $0)) }
      ?? ""
    let timestamp = cached ? #","subscriptionUsageCachedAt":"2026-10-20T00:00:00.000Z""# : ""
    return """
      {"id":"\(id ?? accountID)","type":"claude-code-oauth-token","framework":"claude-code",
       "createdAt":"2026-10-01T00:00:00Z","updatedAt":"2026-10-20T00:00:00Z",
       "isActive":\(id == nil),"needsReconnect":false,"lastRefreshErrorCode":null\(timestamp),
       "subscriptionUsage":{"fiveHour":\(short ?? fiveHour),"weekly":\(weekly)\(windows)}}
      """
  }

  private func list(_ items: [String]) async throws -> [PersonalSubscription] {
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "GET", path: "/api/me/3rd-party-subscriptions")
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(body: #"{"subscriptions":[\#(items.joined(separator: ","))]}"#)
    }
    return try await PersonalSubscriptionService(client: fixture.client).list()
  }

  private func listAndDetail(_ item: String) async throws -> [PersonalSubscription] {
    let accounts = try await list([item])
    let path = "/api/me/subscriptions/\(accountID)"
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "GET", path: path)
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(body: item)
    }
    let detail = try await fixture.client.personalSubscription(id: accountID)
    return [try XCTUnwrap(accounts.first), try XCTUnwrap(detail)]
  }
}

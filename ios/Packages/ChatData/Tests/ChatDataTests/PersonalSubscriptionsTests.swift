import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@MainActor
final class PersonalSubscriptionsTests: XCTestCase {
  private let accountID = "75000000-0000-4000-8000-000000000001"
  private let secondAccountID = "75000000-0000-4000-8000-000000000002"

  func testOmittedAndEmptyModelWindowsPreserveOverallBehavior() async throws {
    let payload = """
      {"subscriptions":[
        {
          "id":"\(accountID)",
          "type":"claude-code-oauth-token",
          "framework":"claude-code",
          "createdAt":"2026-10-01T00:00:00Z",
          "updatedAt":"2026-10-20T00:00:00Z",
          "isActive":true,
          "needsReconnect":false,
          "lastRefreshErrorCode":null,
          "subscriptionUsageCachedAt":"2026-10-20T00:00:00.000Z",
          "subscriptionUsage":{
            "fiveHour":{
              "usedPercent":20,
              "remainingPercent":80,
              "resetAt":"2030-10-20T08:00:00Z",
              "windowSeconds":18000
            },
            "weekly":{
              "usedPercent":70,
              "remainingPercent":30,
              "resetAt":"2030-10-25T00:00:00Z",
              "windowSeconds":604800
            }
          }
        },
        {
          "id":"\(secondAccountID)",
          "type":"claude-code-oauth-token",
          "framework":"claude-code",
          "createdAt":"2026-10-01T00:00:00Z",
          "updatedAt":"2026-10-20T00:00:00Z",
          "isActive":false,
          "needsReconnect":false,
          "lastRefreshErrorCode":null,
          "subscriptionUsage":{
            "fiveHour":{"usedPercent":20,"remainingPercent":80,"resetAt":null,"windowSeconds":null},
            "weekly":{"usedPercent":70,"remainingPercent":30,"resetAt":null,"windowSeconds":null},
            "modelWindows":[]
          }
        }
      ]}
      """
    let accounts = try await loadSubscriptions(payload: payload)
    XCTAssertEqual(accounts.count, 2)

    let omitted = accounts[0]
    XCTAssertEqual(omitted.subscriptionUsageCachedAt?.formatted(.iso8601), "2026-10-20T00:00:00Z")
    XCTAssertNil(accounts[1].subscriptionUsageCachedAt)
    XCTAssertNil(omitted.subscriptionUsage?.modelWindows)
    XCTAssertTrue(omitted.modelUsageWindows.isEmpty)
    XCTAssertEqual(omitted.usageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(omitted.usageWindows.map(\.kind), [.fiveHour, .weekly])
    XCTAssertEqual(omitted.displayUsageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(omitted.limitingUsage?.id, "week")
    XCTAssertEqual(omitted.limitingUsage?.kind, .weekly)
    XCTAssertEqual(omitted.limitingWindow?.remaining, 30)

    let empty = accounts[1]
    XCTAssertEqual(empty.subscriptionUsage?.modelWindows?.isEmpty, true)
    XCTAssertTrue(empty.modelUsageWindows.isEmpty)
    XCTAssertEqual(empty.displayUsageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(empty.limitingUsage?.kind, .weekly)
  }

  func testCodexObservationAndCreditExpiryStayDistinctInSettingsAndResetDetails() async throws {
    let subscription = """
      {
        "id":"\(accountID)",
        "type":"codex-oauth-token",
        "framework":"codex",
        "createdAt":"2026-10-01T00:00:00Z",
        "updatedAt":"2026-10-20T00:00:00Z",
        "needsReconnect":false,
        "lastRefreshErrorCode":null,
        "subscriptionUsageCachedAt":"2026-10-19T22:10:00Z",
        "subscriptionUsage":{
          "fiveHour":{"usedPercent":28,"remainingPercent":72,"resetAt":null,"windowSeconds":18000},
          "weekly":null
        },
        "subscriptionResetSupported":true,
        "subscriptionResetCredits":3,
        "subscriptionResetCreditsNextExpiresAt":"2026-10-25T00:00:00Z"
      }
      """
    let list = try await loadSubscriptions(payload: "{\"subscriptions\":[\(subscription)]}")
    let detail = try await loadSubscription(id: accountID, payload: subscription)
    for account in [try XCTUnwrap(list.first), try XCTUnwrap(detail)] {
      XCTAssertEqual(account.displayUsageWindows.map(\.kind), [.fiveHour])
      XCTAssertEqual(account.subscriptionUsageCachedAt?.formatted(.iso8601), "2026-10-19T22:10:00Z")
      XCTAssertEqual(account.subscriptionResetCredits, 3)
      XCTAssertEqual(
        account.subscriptionResetCreditsNextExpiresAt?.formatted(.iso8601), "2026-10-25T00:00:00Z")
    }
  }

  func testDecodesModelWindowsAndPreservesDisplayOrderAcrossListAndDetail() async throws {
    let subscriptionJSON = """
      {
        "id":"\(accountID)",
        "type":"claude-code-oauth-token",
        "framework":"claude-code",
        "createdAt":"2026-10-01T00:00:00Z",
        "updatedAt":"2026-10-20T00:00:00Z",
        "isActive":true,
        "accountEmail":"claude@example.invalid",
        "planType":"max",
        "needsReconnect":false,
        "lastRefreshErrorCode":null,
        "subscriptionUsage":{
          "fiveHour":{
            "usedPercent":20,
            "remainingPercent":80,
            "resetAt":"2030-10-20T08:00:00Z",
            "windowSeconds":18000
          },
          "weekly":{
            "usedPercent":45,
            "remainingPercent":55,
            "resetAt":"2030-10-25T00:00:00Z",
            "windowSeconds":604800
          },
          "modelWindows":[
            {
              "key":"fable",
              "label":"Fable",
              "usedPercent":28,
              "remainingPercent":72,
              "resetAt":"2030-10-26T00:00:00Z",
              "windowSeconds":604800
            },
            {
              "key":"sonnet",
              "label":"Sonnet",
              "usedPercent":40,
              "remainingPercent":null,
              "resetAt":null,
              "windowSeconds":604800
            }
          ]
        }
      }
      """
    let listAccounts = try await loadSubscriptions(
      payload: "{\"subscriptions\":[\(subscriptionJSON)]}")
    let fromList = try XCTUnwrap(listAccounts.first)
    let detailAccount = try await loadSubscription(id: accountID, payload: subscriptionJSON)
    let fromDetail = try XCTUnwrap(detailAccount)

    for account in [fromList, fromDetail] {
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
      XCTAssertEqual(account.modelUsageWindows[0].window.remaining, 72)
      XCTAssertEqual(
        account.modelUsageWindows[0].window.resetAt?.formatted(.iso8601),
        "2030-10-26T00:00:00Z")
      XCTAssertEqual(account.modelUsageWindows[0].window.windowSeconds, 604800)
      XCTAssertEqual(account.modelUsageWindows[1].window.remaining, 60)
      XCTAssertEqual(
        account.modelUsageWindows[1].window.resetAt?.formatted(.iso8601),
        "2030-10-25T00:00:00Z")
    }
  }

  func testExhaustedWeeklyPoolClampsFiveHourAndModelWindows() async throws {
    let payload = """
      {"subscriptions":[
        {
          "id":"\(accountID)",
          "type":"claude-code-oauth-token",
          "framework":"claude-code",
          "createdAt":"2026-10-01T00:00:00Z",
          "updatedAt":"2026-10-20T00:00:00Z",
          "needsReconnect":false,
          "lastRefreshErrorCode":null,
          "subscriptionUsage":{
            "fiveHour":{"usedPercent":20,"remainingPercent":80,"resetAt":null,"windowSeconds":null},
            "weekly":{
              "usedPercent":100,
              "remainingPercent":0,
              "resetAt":"2030-10-25T00:00:00Z",
              "windowSeconds":null
            },
            "modelWindows":[
              {
                "key":"fable",
                "label":"Fable",
                "usedPercent":28,
                "remainingPercent":72,
                "resetAt":null,
                "windowSeconds":604800
              }
            ]
          }
        },
        {
          "id":"\(secondAccountID)",
          "type":"claude-code-oauth-token",
          "framework":"claude-code",
          "createdAt":"2026-10-01T00:00:00Z",
          "updatedAt":"2026-10-20T00:00:00Z",
          "needsReconnect":false,
          "lastRefreshErrorCode":null,
          "subscriptionUsage":{
            "fiveHour":null,
            "weekly":{
              "usedPercent":100,
              "remainingPercent":null,
              "resetAt":"2030-10-25T00:00:00Z",
              "windowSeconds":null
            },
            "modelWindows":[
              {
                "key":"fable",
                "label":"Fable",
                "usedPercent":50,
                "remainingPercent":50,
                "resetAt":"2030-10-27T00:00:00Z",
                "windowSeconds":null
              }
            ]
          }
        }
      ]}
      """
    let accounts = try await loadSubscriptions(payload: payload)
    XCTAssertEqual(accounts.count, 2)

    let first = accounts[0]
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

    let secondModel = try XCTUnwrap(accounts[1].modelUsageWindows.first)
    XCTAssertEqual(secondModel.window.usedPercent, 100)
    XCTAssertEqual(secondModel.window.remainingPercent, 0)
    XCTAssertEqual(secondModel.window.remaining, 0)
    XCTAssertEqual(secondModel.window.resetAt?.formatted(.iso8601), "2030-10-27T00:00:00Z")
  }

  func testExhaustedModelWindowDoesNotAffectOverallLimitingWindow() async throws {
    let payload = """
      {"subscriptions":[
        {
          "id":"\(accountID)",
          "type":"claude-code-oauth-token",
          "framework":"claude-code",
          "createdAt":"2026-10-01T00:00:00Z",
          "updatedAt":"2026-10-20T00:00:00Z",
          "needsReconnect":false,
          "lastRefreshErrorCode":null,
          "subscriptionUsage":{
            "fiveHour":{"usedPercent":20,"remainingPercent":80,"resetAt":null,"windowSeconds":null},
            "weekly":{"usedPercent":45,"remainingPercent":55,"resetAt":null,"windowSeconds":null},
            "modelWindows":[
              {
                "key":"fable",
                "label":"Fable",
                "usedPercent":100,
                "remainingPercent":0,
                "resetAt":"2030-10-26T00:00:00Z",
                "windowSeconds":null
              }
            ]
          }
        }
      ]}
      """
    let accounts = try await loadSubscriptions(payload: payload)
    let account = try XCTUnwrap(accounts.first)
    XCTAssertEqual(account.usageWindows.map(\.id), ["fiveHour", "week"])
    XCTAssertEqual(account.limitingUsage?.id, "week")
    XCTAssertEqual(account.limitingUsage?.kind, .weekly)
    XCTAssertEqual(account.limitingWindow?.remaining, 55)
    XCTAssertEqual(account.modelUsageWindows.first?.window.remaining, 0)
    XCTAssertEqual(account.displayUsageWindows.map(\.id), ["fiveHour", "week", "model:fable"])
  }

  func testModelWindowsOnlyAccountExposesDisplayWindowsWithoutOverallLimit() async throws {
    let payload = """
      {"subscriptions":[
        {
          "id":"\(accountID)",
          "type":"claude-code-oauth-token",
          "framework":"claude-code",
          "createdAt":"2026-10-01T00:00:00Z",
          "updatedAt":"2026-10-20T00:00:00Z",
          "needsReconnect":false,
          "lastRefreshErrorCode":null,
          "subscriptionUsage":{
            "fiveHour":null,
            "weekly":null,
            "modelWindows":[
              {
                "key":"fable",
                "label":"Fable",
                "usedPercent":36,
                "remainingPercent":64,
                "resetAt":"2030-10-26T00:00:00Z",
                "windowSeconds":null
              }
            ]
          }
        }
      ]}
      """
    let accounts = try await loadSubscriptions(payload: payload)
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
    let payload = """
      {"subscriptions":[
        {
          "id":"\(accountID)",
          "type":"claude-code-oauth-token",
          "framework":"claude-code",
          "createdAt":"2026-10-01T00:00:00Z",
          "updatedAt":"2026-10-20T00:00:00Z",
          "needsReconnect":false,
          "lastRefreshErrorCode":null,
          "subscriptionUsage":{
            "fiveHour":null,
            "weekly":null,
            "modelWindows":[
              {"key":"   ","label":"Blank Key","usedPercent":null,"remainingPercent":50,"resetAt":null,"windowSeconds":null},
              {"key":"blank-label","label":" \\n ","usedPercent":null,"remainingPercent":50,"resetAt":null,"windowSeconds":null},
              {
                "key":"empty",
                "label":"Empty",
                "usedPercent":null,
                "remainingPercent":null,
                "resetAt":null,
                "windowSeconds":null
              },
              {"key":"  fable ","label":" Fable ","usedPercent":null,"remainingPercent":72,"resetAt":null,"windowSeconds":null},
              {"key":"fable","label":"Fable Duplicate","usedPercent":null,"remainingPercent":10,"resetAt":null,"windowSeconds":null},
              {
                "key":"reset-only",
                "label":"Reset Only",
                "usedPercent":null,
                "remainingPercent":null,
                "resetAt":"2030-10-28T00:00:00Z",
                "windowSeconds":null
              }
            ]
          }
        }
      ]}
      """
    let accounts = try await loadSubscriptions(payload: payload)
    let account = try XCTUnwrap(accounts.first)
    XCTAssertEqual(account.modelUsageWindows.map(\.id), ["model:fable", "model:reset-only"])
    XCTAssertEqual(
      account.modelUsageWindows.map(\.kind),
      [.model("Fable"), .model("Reset Only")])
    XCTAssertEqual(account.modelUsageWindows[0].window.remaining, 72)
    XCTAssertNil(account.modelUsageWindows[1].window.remaining)
    XCTAssertEqual(
      account.modelUsageWindows[1].window.resetAt?.formatted(.iso8601),
      "2030-10-28T00:00:00Z")
  }

  private func loadSubscriptions(
    payload: String, file: StaticString = #filePath, line: UInt = #line
  ) async throws -> [PersonalSubscription] {
    let fixture = ChatHTTPFixture.api(file: file, line: line) { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/me/3rd-party-subscriptions"):
        return ChatHTTPResponse(body: payload)
      default:
        throw URLError(.unsupportedURL)
      }
    }
    return try await PersonalSubscriptionService(client: fixture.client).list()
  }

  private func loadSubscription(
    id: String, payload: String, file: StaticString = #filePath, line: UInt = #line
  ) async throws -> PersonalSubscription? {
    let expectedPath = "/api/me/subscriptions/\(id)"
    let fixture = ChatHTTPFixture.api(file: file, line: line) { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", expectedPath):
        return ChatHTTPResponse(body: payload)
      default:
        throw URLError(.unsupportedURL)
      }
    }
    return try await fixture.client.personalSubscription(id: id)
  }
}

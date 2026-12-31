import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@testable import Okou

@MainActor
final class ForYouAutomationTests: XCTestCase {
  private let enabledTitle = String(localized: "Automation enabled", table: "ForYou")

  private func open(_ api: AutomationReminderAPI) async -> WorkspaceStore {
    let http = ChatHTTPFixture.api { try await api.respond(to: $0) }
    let workspace = http.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    await workspace.forYou.beginVisit()
    return workspace
  }

  private func duringRefresh(
    _ feed: ForYouStore, api: AutomationReminderAPI, action: () async -> Void
  ) async {
    let refresh = DraftRequest(expectation(description: "Refresh requested before the action"))
    api.refresh = refresh
    defer { refresh.release() }
    async let load: Void = feed.load()
    await fulfillment(of: [refresh.sent], timeout: 3)
    await action()
    refresh.release()
    await load
  }

  func testConfirmedEnableSurvivesRefreshAndOnlyDismissalIsRetried() async throws {
    let api = AutomationReminderAPI()
    api.dismissStatus = 403
    let feed = await open(api).forYou
    let card = try XCTUnwrap(feed.current)
    await feed.enableAutomation(card)

    XCTAssertTrue(feed.deck.isEnableConfirmed)
    XCTAssertNil(feed.notice)
    XCTAssertNil(feed.error)
    XCTAssertEqual(feed.current?.id, card.id)
    XCTAssertEqual(api.requests, [.read, .enable, .dismiss(card.id)])

    api.details = "Updated description"
    await feed.beginVisit()
    let refreshed = try XCTUnwrap(feed.current)
    guard case .automation(let event) = refreshed.content else {
      return XCTFail("Expected the named automation reminder")
    }
    XCTAssertEqual(event.automationName, "Daily report")
    XCTAssertEqual(event.automationDescription, "Updated description")
    XCTAssertTrue(feed.deck.isEnableConfirmed)
    await feed.enableAutomation(card)
    XCTAssertEqual(api.requests, [.read, .enable, .dismiss(card.id)])

    await feed.dismissEvent(refreshed)
    XCTAssertTrue(feed.deck.isEnableConfirmed)
    XCTAssertNotNil(feed.error)
    api.dismissStatus = 204
    await feed.dismissEvent(refreshed)
    XCTAssertNil(feed.error)
    XCTAssertNil(feed.current)
    XCTAssertFalse(feed.deck.isEnableConfirmed)
    XCTAssertNil(feed.notice)
    XCTAssertEqual(
      api.requests, [.read, .enable, .dismiss(card.id), .dismiss(card.id), .dismiss(card.id)])
  }

  func testConfirmedReminderReturnsAfterHigherPriorityCardsLeave() async throws {
    let api = AutomationReminderAPI()
    api.dismissStatus = 403
    let feed = await open(api).forYou
    let card = try XCTUnwrap(feed.current)
    await feed.enableAutomation(card)

    api.showExpiringCredits = true
    await feed.beginVisit()
    XCTAssertEqual(feed.cards.count, 5)
    XCTAssertFalse(feed.cards.contains { $0.id == card.id })
    XCTAssertFalse(feed.deck.isEnableConfirmed)

    api.showExpiringCredits = false
    await feed.beginVisit()
    let returned = try XCTUnwrap(feed.current)
    XCTAssertEqual(returned.id, card.id)
    XCTAssertTrue(feed.deck.isEnableConfirmed)
    await feed.enableAutomation(returned)
    api.dismissStatus = 204
    await feed.dismissEvent(returned)
    XCTAssertNil(feed.current)
    XCTAssertEqual(api.requests, [.read, .enable, .dismiss(card.id), .dismiss(card.id)])
  }

  func testPendingActionStaysOnTheInitiatingButtonUntilDismissalSettles() async throws {
    let api = AutomationReminderAPI()
    let feed = await open(api).forYou
    let card = try XCTUnwrap(feed.current)
    let first = DraftRequest(expectation(description: "Dismiss after enabling"))
    api.dismissal = first
    api.dismissStatus = 403
    defer { first.release() }
    async let enable: Void = feed.enableAutomation(card)
    await fulfillment(of: [first.sent], timeout: 3)
    XCTAssertEqual(feed.deck.pendingAction, .enableAutomation)
    XCTAssertFalse(feed.deck.isEnableConfirmed)
    XCTAssertNil(feed.notice)
    await feed.dismissEvent(card)
    first.release()
    await enable
    XCTAssertFalse(feed.busy)
    XCTAssertTrue(feed.deck.isEnableConfirmed)

    let retry = DraftRequest(expectation(description: "Retry dismissal"))
    api.dismissal = retry
    api.dismissStatus = 204
    defer { retry.release() }
    async let dismiss: Void = feed.dismissEvent(card)
    await fulfillment(of: [retry.sent], timeout: 3)
    XCTAssertEqual(feed.deck.pendingAction, .dismissEvent)
    XCTAssertTrue(feed.deck.isEnableConfirmed)
    await feed.dismissEvent(card)
    retry.release()
    await dismiss
    XCTAssertFalse(feed.busy)
    XCTAssertNil(feed.current)
    XCTAssertEqual(api.requests, [.read, .enable, .dismiss(card.id), .dismiss(card.id)])
  }

  func testRequiredUpdateOnRefreshStopsEnableBeforeWriting() async throws {
    let api = AutomationReminderAPI()
    let workspace = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    let read = DraftRequest(expectation(description: "Reading the paused automation"))
    api.scheduleRead = read
    api.refreshRequiresUpdate = true
    defer { read.release() }

    var action: Task<Void, Never>?
    await duringRefresh(feed, api: api) {
      action = feed.startAction { await feed.enableAutomation(card) }
      await fulfillment(of: [read.sent], timeout: 3)
    }
    XCTAssertTrue(workspace.needsUpgrade)
    XCTAssertTrue(workspace.isClosed)
    read.release()
    await action?.value
    XCTAssertEqual(api.requests, [.read])
  }

  func testRequiredUpdateDuringDismissalBlocksRetry() async throws {
    let api = AutomationReminderAPI()
    api.dismissStatus = 426
    let workspace = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    await feed.enableAutomation(card)

    XCTAssertTrue(workspace.needsUpgrade)
    XCTAssertTrue(workspace.isClosed)
    XCTAssertFalse(feed.deck.isEnableConfirmed)
    XCTAssertNil(feed.notice)
    await feed.dismissEvent(card)
    XCTAssertEqual(api.requests, [.read, .enable, .dismiss(card.id)])
  }

  func testASecondPauseOfTheSameAutomationCanBeEnabled() async throws {
    let api = AutomationReminderAPI()
    api.enabled = true
    api.dismissStatus = 403
    let feed = await open(api).forYou
    let first = try XCTUnwrap(feed.current)
    await feed.enableAutomation(first)
    XCTAssertTrue(feed.deck.isEnableConfirmed)
    XCTAssertEqual(api.requests, [.read, .dismiss(first.id)])

    api.eventID = storeEventID(2)
    api.enabled = false
    api.dismissStatus = 404
    await feed.load()
    let next = try XCTUnwrap(feed.current)
    XCTAssertEqual(next.id, api.eventID)
    XCTAssertFalse(feed.deck.isEnableConfirmed)
    await feed.enableAutomation(first)
    await feed.enableAutomation(next)
    XCTAssertNil(feed.current)
    XCTAssertEqual(feed.notice?.text, enabledTitle)
    XCTAssertEqual(api.requests, [.read, .dismiss(first.id), .read, .enable, .dismiss(next.id)])
  }

  func testFailedEnableKeepsThePauseActionableWithoutDismissingIt() async throws {
    let api = AutomationReminderAPI()
    api.failEnable = true
    let feed = await open(api).forYou
    let card = try XCTUnwrap(feed.current)
    await duringRefresh(feed, api: api) { await feed.enableAutomation(card) }
    XCTAssertEqual(feed.current?.id, card.id)
    XCTAssertEqual(feed.error, "Enable failed")
    XCTAssertFalse(feed.deck.isEnableConfirmed)
    XCTAssertNil(feed.notice)
    XCTAssertEqual(api.requests, [.read, .enable])

    api.failEnable = false
    await feed.enableAutomation(card)
    XCTAssertNil(feed.error)
    XCTAssertNil(feed.current)
    XCTAssertEqual(feed.notice?.text, enabledTitle)
    XCTAssertEqual(api.requests, [.read, .enable, .read, .enable, .dismiss(card.id)])
  }

  func testDismissAloneSurvivesALateRefreshWithoutTouchingTheSchedule() async throws {
    let api = AutomationReminderAPI()
    let feed = await open(api).forYou
    let card = try XCTUnwrap(feed.current)
    await duringRefresh(feed, api: api) { await feed.dismissEvent(card) }
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.notice)
    XCTAssertNil(feed.error)
    XCTAssertEqual(api.requests, [.dismiss(card.id)])
  }
}

@MainActor
private final class AutomationReminderAPI {
  enum Request: Equatable {
    case read, enable
    case dismiss(String)
  }

  private let automationID = storeEventID(10)
  var eventID = storeEventID(1)
  var details = "Daily summary"
  var enabled = false
  var showExpiringCredits = false
  var failEnable = false
  var dismissStatus = 204
  var dismissal: DraftRequest?
  var scheduleRead: DraftRequest?
  var refresh: DraftRequest?
  var refreshRequiresUpdate = false
  var requests: [Request] = []

  private func event(
    id: String, priority: Decimal, createdAt: String, expiresAt: String?,
    content: [String: MessageJSON]
  ) -> MessageJSON {
    .object([
      "id": .string(id), "type": .string("event"), "sourceType": .string("platform-event"),
      "priority": .number(priority), "createdAt": .string(createdAt),
      "updatedAt": .string(createdAt),
      "expiresAt": expiresAt.map(MessageJSON.string) ?? .null,
      "state": .object(["status": .string("active")]), "content": .object(content)
    ])
  }

  private var automationSummary: ChatHTTPResponse {
    .init(
      body: """
        {"id":"\(automationID)","ownerUserId":"\(ChatHTTPFixture.userID)","enabled":\(enabled),
        "chatThreadId":null,"nextRunAt":"2026-09-18T08:00:00.000Z","lastRunAt":"\(storeDate)",
        "official":null,"kind":"schedule","scheduleSummary":"Daily at 08:00 UTC",
        "schedule":{"type":"cron","cronExpression":"0 8 * * *","timezone":"UTC"}}
        """)
  }

  func respond(to request: URLRequest) async throws -> ChatHTTPResponse {
    let path = "/api/workflow-automations/\(automationID)"
    if matchesChatRequest(
      request, method: "GET", path: "/api/feed/items", query: ["creditExpiry": "1"])
    {
      if showExpiringCredits {
        let reminders = (0..<5).map { index -> MessageJSON in
          let expiry = "2026-09-17T1\(index):00:00.000Z"
          let item = event(
            id: storeEventID(20 + index), priority: 2_147_483_647,
            createdAt: "2026-09-17T09:00:00.000Z", expiresAt: expiry,
            content: [
              "eventType": .string("purchased-credit-expiry"), "daysBeforeExpiry": .number(1),
              "remainingCredits": .number(10), "creditExpiresAt": .string(expiry)
            ])
          return .object(["position": .number(Decimal(index)), "item": item])
        }
        return try .init(json: ["items": [], "creditExpiryReminders": reminders])
      }
      let reminder = event(
        id: eventID, priority: 0, createdAt: storeDate, expiresAt: nil,
        content: [
          "eventType": .string("automation-disabled"), "automationId": .string(automationID),
          "workflowId": .string(storeEventID(11)),
          "workspaceId": .string(ChatHTTPFixture.workspaceID),
          "automationName": .string("Daily report"), "automationDescription": .string(details),
          "consecutiveFailures": .number(3), "recoveryScheduled": .bool(true),
          "disabledAt": .string(storeDate)
        ])
      await refresh?.intercept()
      if refreshRequiresUpdate { return try .accessFailure(426, message: "Update required") }
      return try .init(json: ["items": [reminder]])
    }
    if matchesChatRequest(request, method: "GET", path: path) {
      requests.append(.read)
      await scheduleRead?.intercept()
      return automationSummary
    }
    if matchesChatRequest(request, method: "POST", path: "\(path)/enable") {
      requests.append(.enable)
      if failEnable {
        return .init(status: 409, errorCode: "CONFLICT", message: "Enable failed")
      }
      enabled = true
      return automationSummary
    }
    if matchesChatRequest(request, method: "POST", path: "/api/feed/items/\(eventID)/dismiss") {
      requests.append(.dismiss(eventID))
      await dismissal?.intercept()
      if dismissStatus == 204 { return .init(status: 204, body: "") }
      if dismissStatus == 404 { return try .accessFailure(404, message: "Already dismissed") }
      if dismissStatus == 426 { return try .accessFailure(426, message: "Update required") }
      if dismissStatus == 403 { return try .accessFailure(403, message: "Dismissal failed") }
    }
    throw URLError(.unsupportedURL)
  }
}

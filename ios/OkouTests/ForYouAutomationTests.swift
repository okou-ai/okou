import ChatData
import ChatDataTestSupport
import XCTest

@testable import Okou

@MainActor
final class ForYouAutomationTests: XCTestCase {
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
    api.dismissStatus = 503
    let feed = await open(api).forYou
    let card = try XCTUnwrap(feed.current)
    await feed.enableAutomation(card)

    let confirmation = try XCTUnwrap(feed.deck.enabledReminder)
    XCTAssertEqual(confirmation.title, String(localized: "Automation enabled"))
    XCTAssertEqual(
      confirmation.message, String(localized: "Couldn’t dismiss this reminder. Try again."))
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
    XCTAssertEqual(feed.deck.enabledReminder, confirmation)
    await feed.enableAutomation(card)
    XCTAssertEqual(api.requests, [.read, .enable, .dismiss(card.id)])

    await feed.dismissEvent(refreshed)
    XCTAssertEqual(feed.deck.enabledReminder, confirmation)
    XCTAssertNotNil(feed.error)
    api.dismissStatus = 204
    await feed.dismissEvent(refreshed)
    XCTAssertNil(feed.error)
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.deck.enabledReminder)
    XCTAssertNil(feed.notice)
    XCTAssertEqual(
      api.requests, [.read, .enable, .dismiss(card.id), .dismiss(card.id), .dismiss(card.id)])
  }

  func testConfirmedReminderReturnsAfterHigherPriorityCardsLeave() async throws {
    let api = AutomationReminderAPI()
    api.dismissStatus = 503
    let feed = await open(api).forYou
    let card = try XCTUnwrap(feed.current)
    await feed.enableAutomation(card)

    api.showExpiringCredits = true
    await feed.beginVisit()
    XCTAssertEqual(feed.cards.count, 5)
    XCTAssertFalse(feed.cards.contains { $0.id == card.id })
    XCTAssertNil(feed.deck.enabledReminder)

    api.showExpiringCredits = false
    await feed.beginVisit()
    let returned = try XCTUnwrap(feed.current)
    XCTAssertEqual(returned.id, card.id)
    XCTAssertEqual(feed.deck.enabledReminder?.title, String(localized: "Automation enabled"))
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
    api.dismissStatus = 503
    defer { first.release() }
    async let enable: Void = feed.enableAutomation(card)
    await fulfillment(of: [first.sent], timeout: 3)
    XCTAssertEqual(feed.deck.pendingAction, .enableAutomation)
    await feed.dismissEvent(card)
    first.release()
    await enable
    XCTAssertFalse(feed.busy)
    XCTAssertNotNil(feed.deck.enabledReminder)

    let retry = DraftRequest(expectation(description: "Retry dismissal"))
    api.dismissal = retry
    api.dismissStatus = 204
    defer { retry.release() }
    async let dismiss: Void = feed.dismissEvent(card)
    await fulfillment(of: [retry.sent], timeout: 3)
    XCTAssertEqual(feed.deck.pendingAction, .dismissEvent)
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
    XCTAssertNil(feed.deck.enabledReminder)
    XCTAssertNil(feed.notice)
    await feed.dismissEvent(card)
    XCTAssertEqual(api.requests, [.read, .enable, .dismiss(card.id)])
  }

  func testASecondPauseOfTheSameAutomationCanBeEnabled() async throws {
    let api = AutomationReminderAPI()
    api.enabled = true
    api.dismissStatus = 503
    let feed = await open(api).forYou
    let first = try XCTUnwrap(feed.current)
    await feed.enableAutomation(first)
    XCTAssertEqual(feed.deck.enabledReminder?.title, String(localized: "Automation enabled"))
    XCTAssertEqual(api.requests, [.read, .dismiss(first.id)])

    api.eventID = storeEventID(2)
    api.enabled = false
    api.dismissStatus = 404
    await feed.load()
    let next = try XCTUnwrap(feed.current)
    XCTAssertEqual(next.id, api.eventID)
    XCTAssertNil(feed.deck.enabledReminder)
    await feed.enableAutomation(first)
    await feed.enableAutomation(next)
    XCTAssertNil(feed.current)
    XCTAssertEqual(feed.notice?.text, String(localized: "Automation enabled"))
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
    XCTAssertNil(feed.deck.enabledReminder)
    XCTAssertNil(feed.notice)
    XCTAssertEqual(api.requests, [.read, .enable])

    api.failEnable = false
    await feed.enableAutomation(card)
    XCTAssertNil(feed.error)
    XCTAssertNil(feed.current)
    XCTAssertEqual(feed.notice?.text, String(localized: "Automation enabled"))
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

  func respond(to request: URLRequest) async throws -> ChatHTTPResponse {
    let automationID = storeEventID(10)
    let path = "/api/workflow-automations/\(automationID)"
    if matchesChatRequest(
      request, method: "GET", path: "/api/feed/items", query: ["creditExpiry": "1"])
    {
      if showExpiringCredits {
        let reminders = (0..<5).map { index in
          """
          {"position":\(index),"item":{"type":"event","id":"\(storeEventID(20 + index))",
          "state":{"status":"active"},
          "content":{"eventType":"purchased-credit-expiry","daysBeforeExpiry":1,
          "remainingCredits":10,"creditExpiresAt":"2026-09-17T1\(index):00:00.000Z"}}}
          """
        }
        return .init(
          body: "{\"items\":[],\"creditExpiryReminders\":[\(reminders.joined(separator: ","))]}")
      }
      let body = """
        {"items":[{"type":"event","id":"\(eventID)","state":{"status":"active"},
        "content":{"eventType":"automation-disabled","automationId":"\(automationID)",
        "automationName":"Daily report","automationDescription":"\(details)",
        "consecutiveFailures":3,"recoveryScheduled":true,"disabledAt":"\(storeDate)"}}]}
        """
      await refresh?.intercept()
      if refreshRequiresUpdate { return try .accessFailure(426, message: "Update required") }
      return .init(body: body)
    }
    if matchesChatRequest(request, method: "GET", path: path) {
      requests.append(.read)
      await scheduleRead?.intercept()
      return .init(body: "{\"enabled\":\(enabled)}")
    }
    if matchesChatRequest(request, method: "POST", path: "\(path)/enable") {
      requests.append(.enable)
      if failEnable {
        return .init(status: 503, errorCode: "SERVICE_UNAVAILABLE", message: "Enable failed")
      }
      enabled = true
      return .init(body: #"{"enabled":true}"#)
    }
    if matchesChatRequest(request, method: "POST", path: "/api/feed/items/\(eventID)/dismiss") {
      requests.append(.dismiss(eventID))
      await dismissal?.intercept()
      if dismissStatus == 204 { return .init(status: 204, body: "") }
      if dismissStatus == 404 { return try .accessFailure(404, message: "Already dismissed") }
      if dismissStatus == 426 { return try .accessFailure(426, message: "Update required") }
      return .init(
        status: dismissStatus, errorCode: "SERVICE_UNAVAILABLE", message: "Dismissal failed")
    }
    throw URLError(.unsupportedURL)
  }
}

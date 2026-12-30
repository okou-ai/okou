import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@testable import Okou

@MainActor
final class ForYouRequiredUpdateTests: XCTestCase {
  private func makeWorkspace(_ api: ForYouUpgradeAPI) -> WorkspaceStore {
    let http = ChatHTTPFixture.api { try await api.respond(to: $0) }
    let workspace = WorkspaceStore(
      client: http.client, webURL: http.baseURL, readRetrySleep: { _ in })
    addTeardownBlock { @MainActor in await workspace.close().value }
    return workspace
  }

  func testSummaryRequiredUpdateBlocksWorkspaceWithoutFollowUpWork() async throws {
    let api = ForYouUpgradeAPI()
    api.summaryStatus = 426
    let workspace = makeWorkspace(api)

    let summary = try workspace.graph.get(workspace.forYou.summary)
    do {
      _ = try await summary.value
      XCTFail("Expected HTTP 426 from For You summary")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 426)
      XCTAssertEqual(error.serverCode, "IOS_UPDATE_REQUIRED")
    }

    XCTAssertTrue(workspace.needsUpgrade)
    XCTAssertTrue(workspace.isClosed)
    XCTAssertEqual(api.requests, [.summary])

    workspace.requestRefresh(.forYou)
    await workspace.refresh([.forYou])
    await workspace.forYou.beginVisit()
    await workspace.forYou.load()
    await workspace.forYou.loadReflection()
    XCTAssertNil(workspace.forYou.startAction { XCTFail("Closed workspace started an action") })
    XCTAssertThrowsError(try workspace.settingsResources.refreshForYouSummary()) { error in
      XCTAssertTrue(error is CancellationError)
    }
    XCTAssertThrowsError(try workspace.graph.get(workspace.forYou.summary)) { error in
      XCTAssertTrue(error is CancellationError)
    }
    XCTAssertEqual(api.requests, [.summary])
  }

  func testReadReceiptRequiredUpdateBlocksWorkspaceWithoutRefreshFollowUp() async throws {
    let api = ForYouUpgradeAPI()
    api.hasUnread = true
    api.hasCard = true
    api.readStatus = 426
    let workspace = makeWorkspace(api)
    let initialUnread = try await workspace.graph.get(workspace.forYou.summary).value
    XCTAssertTrue(initialUnread)
    await workspace.forYou.beginVisit()
    let card = try XCTUnwrap(workspace.forYou.current)

    await workspace.forYou.read(card.id)

    XCTAssertTrue(workspace.needsUpgrade)
    XCTAssertTrue(workspace.isClosed)
    XCTAssertNil(workspace.resumePendingRefresh())
    XCTAssertEqual(api.requests, [.summary, .items, .markRead(card.id)])

    await workspace.forYou.read(card.id)
    await workspace.forYou.load()
    await workspace.refresh([.forYou])
    XCTAssertEqual(api.requests, [.summary, .items, .markRead(card.id)])
  }

  func testReflectionRequiredUpdateBlocksWorkspaceWithoutFollowUpWork() async throws {
    let api = ForYouUpgradeAPI()
    api.hasCard = false
    api.reflectionText = "Existing letter"
    let workspace = makeWorkspace(api)
    await workspace.forYou.beginVisit()
    await workspace.forYou.loadReflection()
    XCTAssertEqual(workspace.forYou.deck.reflection, "Existing letter")
    XCTAssertFalse(workspace.needsUpgrade)

    api.reflectionStatus = 426
    await workspace.forYou.loadReflection()

    XCTAssertTrue(workspace.needsUpgrade)
    XCTAssertTrue(workspace.isClosed)
    XCTAssertEqual(workspace.forYou.deck.reflection, "Existing letter")
    XCTAssertNil(workspace.forYou.error)
    XCTAssertEqual(api.requests, [.items, .reflection, .reflection])

    await workspace.forYou.load()
    await workspace.forYou.loadReflection()
    await workspace.refresh([.forYou])
    XCTAssertEqual(api.requests, [.items, .reflection, .reflection])
  }

  func testTransientErrorsAndUnavailableContentKeepWorkspaceUsable() async throws {
    let api = ForYouUpgradeAPI()
    api.summaryStatus = 503
    let workspace = makeWorkspace(api)

    do {
      _ = try await workspace.graph.get(workspace.forYou.summary).value
      XCTFail("Expected HTTP 503 from For You summary")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 503)
    }
    XCTAssertFalse(workspace.needsUpgrade)
    XCTAssertFalse(workspace.isClosed)

    api.summaryStatus = 200
    api.hasUnread = true
    try workspace.settingsResources.refreshForYouSummary()
    let initialSummary = try workspace.graph.get(workspace.forYou.summary)
    let initialUnread = try await initialSummary.value
    XCTAssertTrue(initialUnread)

    api.hasCard = true
    api.readStatus = 503
    api.hasUnread = false
    await workspace.forYou.beginVisit()
    let card = try XCTUnwrap(workspace.forYou.current)
    await workspace.forYou.read(card.id)
    XCTAssertFalse(workspace.needsUpgrade)
    XCTAssertFalse(workspace.isClosed)
    try await waitForBusinessResult(watching: workspace.forYou.summary, in: workspace.graph) {
      (try? workspace.graph.get(workspace.forYou.summary)) != initialSummary
    }
    let refreshedUnread = try await workspace.graph.get(workspace.forYou.summary).value
    XCTAssertFalse(refreshedUnread)

    api.readStatus = 404
    let beforeMissingRead = api.requests.count
    await workspace.forYou.read(card.id)
    await workspace.forYou.read(card.id)
    XCTAssertEqual(
      api.requests.dropFirst(beforeMissingRead).filter { $0 == .markRead(card.id) }.count, 1)

    api.hasCard = false
    api.reflectionText = "Warm note"
    await workspace.forYou.beginVisit()
    await workspace.forYou.loadReflection()
    XCTAssertEqual(workspace.forYou.deck.reflection, "Warm note")

    api.reflectionText = nil
    await workspace.forYou.loadReflection()
    XCTAssertNil(workspace.forYou.deck.reflection)
    XCTAssertNil(workspace.forYou.error)
    XCTAssertFalse(workspace.needsUpgrade)

    api.reflectionText = "Another note"
    await workspace.forYou.loadReflection()
    XCTAssertEqual(workspace.forYou.deck.reflection, "Another note")

    api.reflectionStatus = 503
    await workspace.forYou.loadReflection()
    XCTAssertNil(workspace.forYou.deck.reflection)
    XCTAssertNil(workspace.forYou.error)
    XCTAssertTrue(workspace.forYou.deck.loaded)
    XCTAssertFalse(workspace.needsUpgrade)
    XCTAssertFalse(workspace.isClosed)
  }

  func testCancelledRequestsDoNotTriggerRequiredUpdateOrRefresh() async throws {
    let api = ForYouUpgradeAPI()
    api.summaryStatus = 426
    let summaryGate = DraftRequest(expectation(description: "Summary in flight"))
    api.summaryGate = summaryGate
    defer { summaryGate.release() }
    let workspace = makeWorkspace(api)

    let summaryTask = try workspace.graph.get(workspace.forYou.summary)
    await fulfillment(of: [summaryGate.sent], timeout: 3)
    summaryTask.cancel()
    summaryGate.release()
    _ = await summaryTask.result
    XCTAssertFalse(workspace.needsUpgrade)
    XCTAssertFalse(workspace.isClosed)

    api.summaryGate = nil
    api.summaryStatus = 200
    api.hasUnread = true
    try workspace.settingsResources.refreshForYouSummary()
    let summaryBeforeRead = try workspace.graph.get(workspace.forYou.summary)
    let unread = try await summaryBeforeRead.value
    XCTAssertTrue(unread)

    api.hasCard = true
    await workspace.forYou.beginVisit()
    let card = try XCTUnwrap(workspace.forYou.current)
    api.readStatus = 426
    let readGate = DraftRequest(expectation(description: "Read receipt in flight"))
    api.readGate = readGate
    defer { readGate.release() }
    let readTask = Task { await workspace.forYou.read(card.id) }
    await fulfillment(of: [readGate.sent], timeout: 3)
    readTask.cancel()
    readGate.release()
    await readTask.value
    XCTAssertFalse(workspace.needsUpgrade)
    XCTAssertFalse(workspace.isClosed)
    if let refresh = workspace.resumePendingRefresh() {
      await refresh.value
      XCTFail("Cancelled read receipt should not request a For You refresh")
    }
    XCTAssertEqual(try workspace.graph.get(workspace.forYou.summary), summaryBeforeRead)

    api.hasCard = false
    api.reflectionText = "Keep me"
    await workspace.forYou.beginVisit()
    await workspace.forYou.loadReflection()
    XCTAssertEqual(workspace.forYou.deck.reflection, "Keep me")
    api.reflectionStatus = 426
    let reflectionGate = DraftRequest(expectation(description: "Reflection in flight"))
    api.reflectionGate = reflectionGate
    defer { reflectionGate.release() }
    let reflectionTask = Task { await workspace.forYou.loadReflection() }
    await fulfillment(of: [reflectionGate.sent], timeout: 3)
    reflectionTask.cancel()
    reflectionGate.release()
    await reflectionTask.value
    XCTAssertFalse(workspace.needsUpgrade)
    XCTAssertFalse(workspace.isClosed)
    XCTAssertEqual(workspace.forYou.deck.reflection, "Keep me")
  }

  func testRetiredWorkspaceRequiredUpdatesCannotAffectItsReplacement() async throws {
    let summaryAPI = ForYouUpgradeAPI()
    summaryAPI.summaryStatus = 426
    let summaryGate = DraftRequest(expectation(description: "Retired summary in flight"))
    summaryAPI.summaryGate = summaryGate
    defer { summaryGate.release() }
    let retiredSummary = makeWorkspace(summaryAPI)
    let summaryTask = try retiredSummary.graph.get(retiredSummary.forYou.summary)
    await fulfillment(of: [summaryGate.sent], timeout: 3)

    let readAPI = ForYouUpgradeAPI()
    readAPI.hasCard = true
    readAPI.readStatus = 426
    let retiredRead = makeWorkspace(readAPI)
    await retiredRead.forYou.beginVisit()
    let card = try XCTUnwrap(retiredRead.forYou.current)
    let readGate = DraftRequest(expectation(description: "Retired read receipt in flight"))
    readAPI.readGate = readGate
    defer { readGate.release() }
    let readTask = Task { await retiredRead.forYou.read(card.id) }
    await fulfillment(of: [readGate.sent], timeout: 3)

    let reflectionAPI = ForYouUpgradeAPI()
    reflectionAPI.hasCard = false
    reflectionAPI.reflectionStatus = 426
    let retiredReflection = makeWorkspace(reflectionAPI)
    await retiredReflection.forYou.beginVisit()
    let reflectionGate = DraftRequest(expectation(description: "Retired reflection in flight"))
    reflectionAPI.reflectionGate = reflectionGate
    defer { reflectionGate.release() }
    let reflectionTask = Task { await retiredReflection.forYou.loadReflection() }
    await fulfillment(of: [reflectionGate.sent], timeout: 3)

    let replacementAPI = ForYouUpgradeAPI()
    replacementAPI.hasUnread = true
    replacementAPI.hasCard = true
    replacementAPI.reflectionText = "Replacement letter"
    let replacement = makeWorkspace(replacementAPI)

    let closingSummary = retiredSummary.close()
    let closingRead = retiredRead.close()
    let closingReflection = retiredReflection.close()
    summaryGate.release()
    readGate.release()
    reflectionGate.release()
    await closingSummary.value
    await closingRead.value
    await closingReflection.value
    _ = await summaryTask.result
    await readTask.value
    await reflectionTask.value

    XCTAssertFalse(retiredSummary.needsUpgrade)
    XCTAssertFalse(retiredRead.needsUpgrade)
    XCTAssertFalse(retiredReflection.needsUpgrade)
    XCTAssertFalse(replacement.needsUpgrade)
    XCTAssertFalse(replacement.isClosed)

    let replacementUnread = try await replacement.graph.get(replacement.forYou.summary).value
    XCTAssertTrue(replacementUnread)
    await replacement.forYou.beginVisit()
    let replacementCard = try XCTUnwrap(replacement.forYou.current)
    await replacement.forYou.read(replacementCard.id)
    replacementAPI.hasCard = false
    await replacement.forYou.beginVisit()
    await replacement.forYou.loadReflection()
    XCTAssertEqual(replacement.forYou.deck.reflection, "Replacement letter")
    XCTAssertFalse(replacement.needsUpgrade)
    XCTAssertFalse(replacement.isClosed)
  }
}

@MainActor
private final class ForYouUpgradeAPI {
  enum Request: Equatable {
    case summary
    case items
    case markRead(String)
    case reflection
  }

  let cardID = storeEventID(1)
  var hasCard = false
  var hasUnread = false
  var summaryStatus = 200
  var readStatus = 204
  var reflectionStatus = 200
  var reflectionText: String?
  var summaryGate: DraftRequest?
  var readGate: DraftRequest?
  var reflectionGate: DraftRequest?
  var requests: [Request] = []

  func respond(to request: URLRequest) async throws -> ChatHTTPResponse {
    if matchesChatRequest(
      request, method: "GET", path: "/api/feed/summary", query: ["creditExpiry": "1"])
    {
      return try await summaryResponse()
    }
    if matchesChatRequest(
      request, method: "GET", path: "/api/feed/items", query: ["creditExpiry": "1"])
    {
      requests.append(.items)
      return itemsResponse()
    }
    if matchesChatRequest(request, method: "POST", path: "/api/feed/items/\(cardID)/read") {
      return try await readResponse()
    }
    if matchesChatRequest(request, method: "GET", path: "/api/feed/reflection") {
      return try await reflectionResponse()
    }
    throw URLError(.unsupportedURL)
  }

  private func summaryResponse() async throws -> ChatHTTPResponse {
    requests.append(.summary)
    await summaryGate?.intercept()
    if summaryStatus == 426 { return try .accessFailure(426, message: "Update required") }
    if summaryStatus != 200 {
      return .init(
        status: summaryStatus, errorCode: "SERVICE_UNAVAILABLE", message: "Summary unavailable")
    }
    return .init(body: #"{"hasUnread":\#(hasUnread)}"#)
  }

  private func itemsResponse() -> ChatHTTPResponse {
    guard hasCard else { return .init(body: #"{"items":[]}"#) }
    let body = """
      {"items":[{"type":"event","id":"\(cardID)","state":{"status":"active"},
      "content":{"eventType":"purchased-credit-expiry","daysBeforeExpiry":1,
      "remainingCredits":10,"creditExpiresAt":"\(storeDate)"}}]}
      """
    return .init(body: body)
  }

  private func readResponse() async throws -> ChatHTTPResponse {
    requests.append(.markRead(cardID))
    await readGate?.intercept()
    if readStatus == 204 { return .init(status: 204, body: "") }
    if readStatus == 404 { return try .accessFailure(404, message: "Not found") }
    if readStatus == 426 { return try .accessFailure(426, message: "Update required") }
    return .init(
      status: readStatus, errorCode: "SERVICE_UNAVAILABLE", message: "Read receipt failed")
  }

  private func reflectionResponse() async throws -> ChatHTTPResponse {
    requests.append(.reflection)
    await reflectionGate?.intercept()
    if reflectionStatus == 426 { return try .accessFailure(426, message: "Update required") }
    if reflectionStatus != 200 {
      return .init(
        status: reflectionStatus, errorCode: "SERVICE_UNAVAILABLE",
        message: "Reflection unavailable")
    }
    guard let reflectionText else { return .init(body: "null") }
    return try .init(json: ["content": reflectionText, "lastUpdatedAt": "2026-12-01T10:00:00Z"])
  }
}

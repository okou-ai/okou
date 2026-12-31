import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class ForYouSuggestionRefreshTests: XCTestCase {
  private let sendError = ChatError.sendUncertain("Unknown delivery").localizedDescription
  private let feedbackError = APIClientError.http(
    status: 403, message: "Feedback failed", code: "FORBIDDEN"
  ).localizedDescription
  private let consumeError = APIClientError.http(
    status: 403, message: "Consume failed", code: "FORBIDDEN"
  ).localizedDescription

  private func open(
    _ api: SuggestionRefreshAPI, failSend: Bool = false,
    sending: @escaping @Sendable () async -> Void = {}
  ) async -> (workspace: WorkspaceStore, service: AttachmentFlowFixture) {
    let service = AttachmentFlowFixture(
      failSend: failSend, sending: sending, feed: { try await api.respond(to: $0) })
    let workspace = WorkspaceStore(
      client: service.http.client, webURL: service.http.baseURL, readRetrySleep: { _ in })
    addTeardownBlock { @MainActor in await workspace.close().value }
    await workspace.forYou.beginVisit()
    return (workspace, service)
  }

  private func duringRefresh(
    _ feed: ForYouStore, api: SuggestionRefreshAPI, action: () async -> Void
  ) async {
    let refresh = DraftRequest(expectation(description: "Refresh requested before the action"))
    api.refresh = refresh
    defer {
      api.refresh = nil
      refresh.release()
    }
    async let load: Void = feed.load()
    await fulfillment(of: [refresh.sent], timeout: 3)
    await action()
    refresh.release()
    await load
  }

  private func firstOption(of card: ForYouCard) -> ForYouOption? {
    guard case .suggestion(let suggestion) = card.content else { return nil }
    return suggestion.options.first
  }

  func testDismissedSuggestionSurvivesALateRefreshAndAcceptsALaterRefresh() async throws {
    let api = SuggestionRefreshAPI()
    let (workspace, _) = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)

    await duringRefresh(feed, api: api) {
      await feed.respond(card, reason: nil)
      api.cardIDs = [storeEventID(2)]
    }
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.error)
    XCTAssertEqual(api.feedbacks.count, 1)
    XCTAssertEqual(api.feedbacks.first?.cardID, card.id)
    XCTAssertEqual(api.feedbacks.first?.kind, "dismissed")

    await feed.beginVisit()
    XCTAssertEqual(feed.current?.id, storeEventID(2))
    XCTAssertNil(feed.error)
    XCTAssertEqual(api.feedbacks.count, 1)
  }

  func testConsumedPresetOptionSurvivesALateRefreshAndAcceptsALaterRefresh() async throws {
    let api = SuggestionRefreshAPI()
    let (workspace, service) = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    let option = try XCTUnwrap(firstOption(of: card))

    await duringRefresh(feed, api: api) {
      let opened = await feed.choose(card, option: option)
      XCTAssertFalse(opened)
      api.cardIDs = [storeEventID(2)]
    }
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.error)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(try service.sentEvents().count, 1)
    XCTAssertEqual(api.consumes, [.init(cardID: card.id, optionID: option.id)])

    await feed.load()
    XCTAssertEqual(feed.current?.id, storeEventID(2))
    XCTAssertNil(feed.error)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(try service.sentEvents().count, 1)
  }

  func testCustomDirectionConsumptionSurvivesALateRefresh() async throws {
    let api = SuggestionRefreshAPI()
    let (workspace, service) = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    XCTAssertTrue(feed.openListedDirection(card))
    let editor = try XCTUnwrap(feed.direction)
    editor.composer.text = "Take the train"

    await duringRefresh(feed, api: api) {
      await feed.sendDirection(card, from: editor)
      api.cardIDs = [storeEventID(2)]
    }
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.direction)
    XCTAssertNil(feed.error)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(try service.sentEvents().count, 1)

    await feed.load()
    XCTAssertEqual(feed.current?.id, storeEventID(2))
  }

  func testLateRefreshDoesNotClearFailedDismissalOrLoseFeedbackRetryIdentity() async throws {
    let api = SuggestionRefreshAPI()
    api.failFeedback = true
    let (workspace, _) = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)

    await duringRefresh(feed, api: api) {
      await feed.respond(card, reason: .later)
    }
    XCTAssertEqual(feed.current?.id, card.id)
    XCTAssertEqual(feed.error, feedbackError)
    XCTAssertEqual(api.feedbacks.count, 1)

    api.failFeedback = false
    await feed.respond(card, reason: .later)
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.error)
    XCTAssertEqual(api.feedbacks.count, 2)
    XCTAssertEqual(api.feedbacks.first?.id, api.feedbacks.last?.id)
    XCTAssertEqual(api.feedbacks.map(\.kind), ["later", "later"])
  }

  func testLateRefreshPreservesFailedPresetSendFeedbackAndRetryIdentity() async throws {
    let api = SuggestionRefreshAPI()
    let (workspace, service) = await open(api, failSend: true)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    let option = try XCTUnwrap(firstOption(of: card))

    await duringRefresh(feed, api: api) {
      let opened = await feed.choose(card, option: option)
      XCTAssertFalse(opened)
    }
    try await verifyPresetRetry(feed, card: card, option: option, api: api, service: service)
  }

  func testLateRefreshAfterFailedConsumeRetriesConsumeWithoutReplayingSend() async throws {
    let api = SuggestionRefreshAPI()
    api.failConsume = true
    let (workspace, service) = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    let option = try XCTUnwrap(firstOption(of: card))

    await duringRefresh(feed, api: api) {
      let opened = await feed.choose(card, option: option)
      XCTAssertFalse(opened)
    }
    XCTAssertEqual(feed.current?.id, card.id)
    XCTAssertEqual(feed.error, consumeError)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(try service.sentEvents().count, 1)
    XCTAssertEqual(api.consumes.count, 1)

    api.failConsume = false
    let retried = await feed.choose(card, option: option)
    XCTAssertFalse(retried)
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.error)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(try service.sentEvents().count, 1)
    XCTAssertEqual(api.consumes.count, 2)
  }

  func testLateRefreshDoesNotClearFailedCustomDirectionOrCloseEditorBeforeRetry() async throws {
    let api = SuggestionRefreshAPI()
    let (workspace, service) = await open(api, failSend: true)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    XCTAssertTrue(feed.openListedDirection(card))
    let editor = try XCTUnwrap(feed.direction)
    editor.composer.text = "Take the train"
    // Return an empty snapshot from the older refresh to verify it cannot close the editor either.
    api.cardIDs = []

    await duringRefresh(feed, api: api) {
      await feed.sendDirection(card, from: editor)
    }
    XCTAssertEqual(feed.current?.id, card.id)
    let retained = try XCTUnwrap(feed.direction)
    XCTAssertEqual(retained.composer.text, "Take the train")
    XCTAssertEqual(feed.error, sendError)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(try service.sentEvents().count, 1)

    await feed.sendDirection(card, from: retained)
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.direction)
    XCTAssertNil(feed.error)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    let events = try service.sentEvents()
    XCTAssertEqual(events.count, 2)
    XCTAssertEqual(events.first, events.last)
  }

  func testLateFailingRefreshDoesNotOverwriteNewerSuggestionActionError() async throws {
    let api = SuggestionRefreshAPI()
    api.failFeedback = true
    let (workspace, _) = await open(api)
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    api.failRefresh = true

    await duringRefresh(feed, api: api) {
      await feed.respond(card, reason: nil)
    }
    XCTAssertEqual(feed.current?.id, card.id)
    XCTAssertEqual(feed.error, feedbackError)
    XCTAssertEqual(api.feedbacks.count, 1)
  }

  func testLateRefreshSettlingDuringSuggestionSendPreservesErrorAndRetryIdentity() async throws {
    let api = SuggestionRefreshAPI()
    let sending = DraftRequest(expectation(description: "Preset suggestion send started"))
    let (workspace, service) = await open(
      api, failSend: true, sending: { await sending.intercept() })
    let feed = workspace.forYou
    let card = try XCTUnwrap(feed.current)
    let option = try XCTUnwrap(firstOption(of: card))
    let refresh = DraftRequest(expectation(description: "Refresh started before choose"))
    api.refresh = refresh
    defer {
      api.refresh = nil
      refresh.release()
      sending.release()
    }

    async let load: Void = feed.load()
    await fulfillment(of: [refresh.sent], timeout: 3)
    async let chooseResult: Bool = feed.choose(card, option: option)
    await fulfillment(of: [sending.sent], timeout: 3)
    refresh.release()
    await load
    XCTAssertTrue(feed.busy)

    sending.release()
    let opened = await chooseResult
    XCTAssertFalse(opened)
    try await verifyPresetRetry(feed, card: card, option: option, api: api, service: service)
  }

  private func verifyPresetRetry(
    _ feed: ForYouStore, card: ForYouCard, option: ForYouOption, api: SuggestionRefreshAPI,
    service: AttachmentFlowFixture
  ) async throws {
    XCTAssertEqual(feed.current?.id, card.id)
    XCTAssertEqual(feed.error, sendError)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    XCTAssertEqual(try service.sentEvents().count, 1)
    XCTAssertTrue(api.consumes.isEmpty)

    let retried = await feed.choose(card, option: option)
    XCTAssertFalse(retried)
    XCTAssertNil(feed.current)
    XCTAssertNil(feed.error)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    let events = try service.sentEvents()
    XCTAssertEqual(events.count, 2)
    XCTAssertEqual(events.first, events.last)
    XCTAssertEqual(api.consumes, [.init(cardID: card.id, optionID: option.id)])
  }

  func testStaleCardActionsAreIgnoredAfterDeckAdvances() async throws {
    let api = SuggestionRefreshAPI()
    let (workspace, service) = await open(api)
    let feed = workspace.forYou
    let stale = try XCTUnwrap(feed.current)
    let option = try XCTUnwrap(firstOption(of: stale))

    api.cardIDs = [storeEventID(2)]
    await feed.load()
    XCTAssertEqual(feed.current?.id, storeEventID(2))

    await feed.respond(stale, reason: nil)
    let opened = await feed.choose(stale, option: option)
    XCTAssertFalse(opened)
    XCTAssertEqual(feed.current?.id, storeEventID(2))
    XCTAssertNil(feed.error)
    XCTAssertTrue(api.feedbacks.isEmpty)
    XCTAssertTrue(api.consumes.isEmpty)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 0)
    XCTAssertTrue(try service.sentEvents().isEmpty)
  }
}

private struct FeedbackBody: Decodable {
  let id: String
  let kind: String
}

private struct ConsumeBody: Decodable {
  let optionId: String
}

@MainActor
private final class SuggestionRefreshAPI {
  struct FeedbackRequest: Equatable {
    let cardID: String
    let id: String
    let kind: String
  }

  struct ConsumeRequest: Equatable {
    let cardID: String
    let optionID: String
  }

  var cardIDs = [storeEventID(1)]
  var failRefresh = false
  var failFeedback = false
  var failConsume = false
  var refresh: DraftRequest?
  var feedbacks: [FeedbackRequest] = []
  var consumes: [ConsumeRequest] = []

  func respond(to request: URLRequest) async throws -> ChatHTTPResponse {
    if matchesChatRequest(
      request, method: "GET", path: "/api/feed/items", query: ["creditExpiry": "1"])
    {
      return try await itemsResponse()
    }
    let path = request.url?.path ?? ""
    if request.httpMethod == "POST", request.url?.query == nil,
      path.hasPrefix("/api/feed/items/"), path.hasSuffix("/suggestion/feedback")
    {
      return try feedbackResponse(request, path: path)
    }
    if request.httpMethod == "POST", request.url?.query == nil,
      path.hasPrefix("/api/feed/items/"), path.hasSuffix("/suggestion/consume")
    {
      return try consumeResponse(request, path: path)
    }
    throw URLError(.unsupportedURL)
  }

  private func itemsResponse() async throws -> ChatHTTPResponse {
    let items = try cardIDs.map { try suggestion($0) }.joined(separator: ",")
    let snapshot = #"{"items":[\#(items)]}"#
    let shouldFail = failRefresh
    await refresh?.intercept()
    if shouldFail {
      return try .accessFailure(403, message: "Refresh failed")
    }
    return .init(body: snapshot)
  }

  private func feedbackResponse(_ request: URLRequest, path: String) throws -> ChatHTTPResponse {
    let cardID = String(
      path.dropFirst("/api/feed/items/".count).dropLast("/suggestion/feedback".count))
    let payload = try JSONDecoder().decode(FeedbackBody.self, from: chatRequestBody(request))
    feedbacks.append(FeedbackRequest(cardID: cardID, id: payload.id, kind: payload.kind))
    if failFeedback {
      return try .accessFailure(403, message: "Feedback failed")
    }
    return .init(body: #"{"restored":false}"#)
  }

  private func consumeResponse(_ request: URLRequest, path: String) throws -> ChatHTTPResponse {
    let cardID = String(
      path.dropFirst("/api/feed/items/".count).dropLast("/suggestion/consume".count))
    let payload = try JSONDecoder().decode(ConsumeBody.self, from: chatRequestBody(request))
    consumes.append(ConsumeRequest(cardID: cardID, optionID: payload.optionId))
    if failConsume {
      return try .accessFailure(403, message: "Consume failed")
    }
    return .init(body: try suggestion(cardID, selected: payload.optionId))
  }

  private func suggestion(_ id: String, selected: String? = nil) throws -> String {
    let status = selected == nil ? "active" : "consumed"
    let option = try JSONEncoder().encodeString(selected)
    return """
      {"type":"suggestion","id":"\(id)","priority":1,
      "createdAt":"\(storeDate)","updatedAt":"\(storeDate)","expiresAt":"2099-01-01T00:00:00Z",
      "customContextVersion":"\(String(repeating: "a", count: 64))",
      "state":{"status":"\(status)","selectedOptionId":\(option),"feedbacks":[]},
      "content":{"title":"Plan a trip","rationale":"Upcoming holiday",
      "options":[{"id":"one","label":"Fly","description":"","threadId":null,
      "draft":{"draftAttachments":[],"draftUserMessage":{"version":1,
      "parts":[{"type":"text","text":"Flights"}]}}}],
      "customOption":{"id":"custom","threadId":null,"draft":{"draftAttachments":[],
      "draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":"Trip","note":[]}]}}}}}
      """
  }
}

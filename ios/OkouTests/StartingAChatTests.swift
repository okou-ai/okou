import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class StartingAChatTests: XCTestCase {
  private func open(_ fixture: AttachmentFlowFixture, disk: CacheTestDirectory? = nil) async
    -> WorkspaceStore
  {
    let app = fixture.http.workspace(draftsIn: disk)
    addTeardownBlock { @MainActor in await app.close().value }
    await app.prepareWorkspaceComposer()
    return app
  }

  func testTypingBeforeDraftHydrationBelongsToThePreparedComposer() async throws {
    let fixture = AttachmentFlowFixture()
    let app = fixture.http.workspace(draftsIn: CacheTestDirectory(owner: self))
    defer { app.close() }
    let initial = app.newComposer
    initial.text = "early edit"
    await app.prepareWorkspaceComposer()
    XCTAssertFalse(initial === app.newComposer)
    XCTAssertEqual(app.newComposer.text, "early edit")
    XCTAssertFalse(initial.hasContent)
  }

  func testTheFirstMessageCreatesAndSelectsOneChatInOneRequest() async throws {
    let service = AttachmentFlowFixture()
    let app = await open(service)
    app.newComposer.text = "train times"
    await app.sendNewChat()
    let sent = try XCTUnwrap(service.state.value.withLock { $0.accepted.first?.message })
    XCTAssertNil(sent.threadId)
    XCTAssertEqual(sent.clientThreadId, try XCTUnwrap(app.selectedThreadID))
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 0)
    XCTAssertEqual(app.selectedConversation?.messages.map(\.text), ["train times"])
    XCTAssertTrue(app.newComposer.text.isEmpty)
    XCTAssertNil(app.shell.firstInput)
  }

  func testStartingInsideAProjectAssignsTheNewChatBeforeItsFirstDelivery() async throws {
    let service = AttachmentFlowFixture()
    let app = await open(service)
    app.startNewChat(projectID: storeThreadID)
    app.newComposer.text = "meeting"
    await app.sendNewChat()
    let sent = try XCTUnwrap(service.state.value.withLock { $0.accepted.first?.message })
    XCTAssertNil(sent.clientThreadId)
    XCTAssertEqual(sent.threadId, AttachmentFlowFixture.threadID)
    let event = try XCTUnwrap(service.sentEvents().first)
    XCTAssertNil(event["cloudBrowserEnabled"])
    XCTAssertNil(event["computerUseHostId"])
    XCTAssertEqual(app.selectedConversation?.thread.projectId, storeThreadID)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
  }

  func testPendingFirstInputIsVisibleBeforeTheServerChoosesAChat() async throws {
    let gate = DraftRequest(expectation(description: "Awaiting first reply"))
    let service = AttachmentFlowFixture(sending: { await gate.intercept() })
    let app = await open(service)
    defer { gate.release() }
    app.newComposer.text = "first draft"
    let task = Task { await app.sendNewChat() }
    await fulfillment(of: [gate.sent], timeout: 3)
    XCTAssertEqual(app.newChatSubmission?.message.text, "first draft")
    XCTAssertNil(app.selectedThreadID)
    XCTAssertTrue(app.isCreating)
    app.newComposer.text = "different draft"
    await app.sendNewChat()
    gate.release()
    await task.value
    XCTAssertEqual(app.newComposer.text, "different draft")
    XCTAssertNil(app.newChatSubmission)
    XCTAssertEqual(try service.sentMessages().count, 1)
  }

  func testPendingFirstVoiceMessageReleasesTheDraftEvenWhenDeliveryFails() async throws {
    let gate = DraftRequest(expectation(description: "Awaiting voice delivery"))
    let service = AttachmentFlowFixture(failSend: true, sending: { await gate.intercept() })
    let app = await open(service)
    defer { gate.release() }
    app.newComposer.text = "Listen to this"
    let clip = VoiceComposerFixture.voiceClipID
    app.newComposer.insertVoiceClip(clip, recordingID: UUID())
    let task = Task { await app.sendNewChat() }
    await fulfillment(of: [gate.sent], timeout: 3)
    XCTAssertEqual(app.newChatSubmission?.message.document?.voiceClipIDs, [clip])
    XCTAssertFalse(app.newComposer.hasContent)
    app.newComposer.text = "Next question"
    gate.release()
    await task.value
    XCTAssertTrue(app.newComposer.document.voiceClipIDs.isEmpty)
    XCTAssertEqual(app.newComposer.text, "Next question")
    XCTAssertNil(app.selectedThreadID)
  }

  func testProjectVoiceMessageUsesTheSubmittedClipAfterTheComposerClears() async throws {
    let service = AttachmentFlowFixture()
    let app = await open(service)
    app.startNewChat(projectID: storeThreadID)
    let clip = VoiceComposerFixture.voiceClipID
    app.newComposer.insertVoiceClip(clip, recordingID: UUID())
    await app.sendNewChat()
    let document = try XCTUnwrap(
      service.state.value.withLock { $0.accepted.first?.message.userMessage })
    let voice = try XCTUnwrap(document.parts.first { $0["type"] == .string("voice") })
    XCTAssertEqual(voice["clips"], .array([.object(["fileId": .string(clip)])]))
    XCTAssertFalse(app.newComposer.hasContent)
  }

  func testAConfirmedFirstPostSurvivesTheAppClosingBeforeTheAcknowledgement() async throws {
    let service = AttachmentFlowFixture(failSend: true, acceptBeforeFailure: true)
    let disk = CacheTestDirectory(owner: self)
    let original = service.http.workspace(draftsIn: disk)
    await original.prepareWorkspaceComposer()
    original.newComposer.text = "start once"
    await original.sendNewChat()
    let id = original.shell.firstInput?.request.threadID
    await original.close().value
    let app = await open(service, disk: disk)
    try await waitForBusinessResult(watching: app) {
      app.shell.firstInput == nil && !app.isCreating && app.selectedThreadID != nil
    }
    let recoveredID = try XCTUnwrap(id)
    XCTAssertEqual(app.selectedThreadID, recoveredID)
    let refreshed = await app.list.refresh(waitForCurrent: true, includingIndicators: false)
    XCTAssertTrue(refreshed)
    XCTAssertEqual(app.selectedThreadID, recoveredID)
    XCTAssertEqual(service.state.value.withLock { $0.statusReads }, 1)
    XCTAssertEqual(try service.sentMessages().count, 1)
    XCTAssertFalse(app.newComposer.hasContent)
  }

  func testCheckingAnUnresolvedFirstMessageDoesNotSendItAgain() async throws {
    let service = AttachmentFlowFixture(failSend: true)
    let app = await open(service)
    app.newComposer.text = "possible delivery"
    await app.sendNewChat()
    await app.checkFirstInput(retry: false)
    XCTAssertNil(app.selectedThreadID)
    XCTAssertNotNil(app.shell.firstInput)
    XCTAssertEqual(try service.sentMessages().count, 1)
    app.keepFirstInputDraft()
    XCTAssertNil(app.shell.firstInput)
    XCTAssertEqual(app.newComposer.text, "possible delivery")
    XCTAssertNil(app.error)
  }

  func testExplicitRetryPublishesTheSavedFirstMessageWithItsOriginalIdentity() async throws {
    let service = AttachmentFlowFixture(failSend: true)
    let app = await open(service)
    app.newComposer.text = "first"
    await app.sendNewChat()
    let saved = try XCTUnwrap(app.shell.firstInput)
    await app.checkFirstInput(retry: true)
    XCTAssertEqual(app.selectedThreadID, saved.request.threadID)
    let events = try service.sentEvents()
    XCTAssertEqual(events.count, 2)
    for event in events {
      XCTAssertEqual(event["clientEventId"]?.string, saved.message.id)
      XCTAssertNil(event["cloudBrowserEnabled"])
      XCTAssertNil(event["computerUseHostId"])
    }
    XCTAssertEqual(service.state.value.withLock { $0.accepted.count }, 1)
  }

  private func completedForYou(
    responses: [ChatHTTPResponse], holdingFirst: DraftRequest? = nil
  ) async -> WorkspaceStore {
    let responses = Mutex(responses)
    let service = AttachmentFlowFixture(
      feed: { request in
        if matchesChatRequest(
          request, method: "GET", path: "/api/feed/items", query: ["creditExpiry": "1"])
        {
          return .init(body: #"{"items":[]}"#)
        }
        guard matchesChatRequest(request, method: "GET", path: "/api/feed/reflection"),
          let response = responses.withLock({ values -> ChatHTTPResponse? in
            values.isEmpty ? nil : values.removeFirst()
          })
        else { throw URLError(.unsupportedURL) }
        await holdingFirst?.intercept()
        return response
      })
    let app = await open(service)
    await app.forYou.beginVisit()
    return app
  }

  func testCompletedForYouShowsTheLetterAndClearsItWhenUnavailable() async throws {
    let workspace = await completedForYou(responses: [
      .init(body: #"{"content":"First line\nSecond line","lastUpdatedAt":"2026-12-01T10:00:00Z"}"#),
      .init(body: "null"),
      .init(body: #"{"content":"New letter","lastUpdatedAt":"2026-12-02T10:00:00Z"}"#),
      try .accessFailure(403, message: "Reflection unavailable")
    ])
    let feed = workspace.forYou
    await feed.loadReflection()
    XCTAssertEqual(feed.deck.reflection, "First line\nSecond line")
    await feed.loadReflection()
    XCTAssertNil(feed.deck.reflection)
    XCTAssertNil(feed.error)
    await feed.loadReflection()
    XCTAssertEqual(feed.deck.reflection, "New letter")
    await feed.loadReflection()
    XCTAssertNil(feed.deck.reflection)
    XCTAssertNil(feed.error)
    XCTAssertTrue(feed.deck.loaded)
    XCTAssertFalse(workspace.needsUpgrade)
    XCTAssertFalse(workspace.isClosed)
  }

  func testRefreshingTheLetterKeepsTheNewResultWhenTheInitialReadFailsLate() async throws {
    let initial = DraftRequest(expectation(description: "Initial letter request"))
    let workspace = await completedForYou(
      responses: [
        try .accessFailure(403, message: "Reflection unavailable"),
        .init(body: #"{"content":"Fresh letter","lastUpdatedAt":"2026-12-01T10:00:00Z"}"#)
      ], holdingFirst: initial)
    let feed = workspace.forYou
    async let first: Void = feed.loadReflection()
    await fulfillment(of: [initial.sent], timeout: 3)
    await feed.load()
    await feed.loadReflection()
    XCTAssertEqual(feed.deck.reflection, "Fresh letter")
    initial.release()
    await first
    XCTAssertEqual(feed.deck.reflection, "Fresh letter")
  }

  func testForYouDirectionRetriesTheSameMessageWithoutBrowserOverrides() async throws {
    let service = AttachmentFlowFixture(
      failSend: true,
      feed: { request in
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/feed/items", query: ["creditExpiry": "1"])
        else { throw URLError(.unsupportedURL) }
        return .init(
          body: """
            {"items":[{"type":"suggestion","id":"\(storeEventID(1))","priority":1,
            "createdAt":"\(storeDate)","updatedAt":"\(storeDate)","expiresAt":"2099-01-01T00:00:00Z",
            "customContextVersion":"\(String(repeating: "a", count: 64))",
            "state":{"status":"active","selectedOptionId":null,"feedbacks":[]},
            "content":{"title":"Plan a trip","rationale":"Upcoming holiday",
            "options":[{"id":"one","label":"Fly","description":"","threadId":null,
            "draft":{"draftAttachments":[],"draftUserMessage":{"version":1,
            "parts":[{"type":"text","text":"Flights"}]}}}],
            "customOption":{"id":"custom","threadId":null,"draft":{"draftAttachments":[],
            "draftUserMessage":{"version":1,"parts":[{"type":"feedback","quote":"Trip","note":[]}]}}}}}]}
            """)
      })
    let app = await open(service)
    let feed = app.forYou
    await feed.beginVisit()
    let card = try XCTUnwrap(feed.current)
    XCTAssertTrue(feed.openListedDirection(card))
    let editor = try XCTUnwrap(feed.direction)
    editor.composer.text = "Take the train"
    await feed.sendDirection(card, from: editor)
    XCTAssertNotNil(feed.error)
    await feed.sendDirection(card, from: editor)
    XCTAssertNil(feed.current)
    XCTAssertEqual(service.state.value.withLock { $0.creations }, 1)
    let events = try service.sentEvents()
    XCTAssertEqual(events.count, 2)
    let sent = try XCTUnwrap(events.first)
    XCTAssertEqual(sent, events.last)
    XCTAssertNil(sent["cloudBrowserEnabled"])
    XCTAssertNil(sent["computerUseHostId"])
    let document = try XCTUnwrap(
      service.state.value.withLock { $0.accepted.first?.message.userMessage })
    let quote = try XCTUnwrap(document.parts.first { $0["type"] == .string("feedback") })
    let note = MessageJSON.object(["type": .string("text"), "text": .string("Take the train")])
    XCTAssertEqual(quote["note"], .array([note]))
  }

  func testACorruptPendingRecordCannotBeReplacedByAnUnrelatedSubmission() async throws {
    let service = AttachmentFlowFixture()
    let files = CacheTestDirectory(owner: self)
    try files.drafts(for: service.http).save(
      "older format", key: ChatDraftTarget.workspace.pendingKey)
    let app = await open(service, disk: files)
    app.newComposer.text = "leave here"
    await app.sendNewChat()
    XCTAssertNotNil(app.error)
    XCTAssertTrue(try service.sentMessages().isEmpty)
    XCTAssertEqual(app.newComposer.text, "leave here")
  }

  func testCancellingAnOldVoiceShortcutDoesNotConsumeTheNewChatShortcut() async throws {
    let service = AttachmentFlowFixture()
    let app = await open(service)
    let pending = NewChatRequests()
    pending.request(startVoiceInput: true)
    let voice = try XCTUnwrap(pending.pendingID)
    pending.request()
    let current = try XCTUnwrap(pending.pendingID)
    pending.consume(voice)
    pending.cancelPendingVoiceInput()
    XCTAssertFalse(pending.open(in: app))
    XCTAssertEqual(pending.pendingID, current)
    app.setPhase(.active)
    XCTAssertTrue(pending.open(in: app))
    XCTAssertEqual(pending.openedID, current)
    XCTAssertFalse(pending.open(in: app))
  }

  func testGreetingPreservesWordsAndTheirPunctuationAcrossScripts() {
    for text in ["Sur quoi travaillons-nous, Mia\u{00A0}?", "今天有什么新想法，Mia？", "👋"] {
      let words = NewChatGreetingSegments.ranges(in: text).map { text[$0] }
      XCTAssertEqual(words.joined(), text)
      if text.contains("-") {
        XCTAssertTrue(words.contains { $0.hasPrefix("travaillons-nous,") })
      }
      XCTAssertFalse(words.contains { $0.allSatisfy { $0.isPunctuation || $0.isWhitespace } })
    }
  }

  func testLongGreetingFinishesItsWordStaggerWithin560Milliseconds() {
    let span = NewChatGreetingSegments.stepDuration(segmentCount: 12) * 12
    XCTAssertGreaterThan(span, 0)
    XCTAssertLessThanOrEqual(span, 0.56 + 0.0001)
  }
}

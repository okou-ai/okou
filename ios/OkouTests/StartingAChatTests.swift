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
    app.newModelSelection.connectors.setDraftCloudBrowserEnabled(true)
    app.newComposer.text = "meeting"
    await app.sendNewChat()
    let sent = try XCTUnwrap(service.state.value.withLock { $0.accepted.first?.message })
    XCTAssertNil(sent.clientThreadId)
    XCTAssertEqual(sent.threadId, AttachmentFlowFixture.threadID)
    XCTAssertEqual(try service.sentMessages().first?.cloudBrowserEnabled, true)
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
    XCTAssertEqual(app.selectedThreadID, try XCTUnwrap(id))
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
    app.newModelSelection.connectors.setDraftCloudBrowserEnabled(false)
    app.newComposer.text = "first"
    await app.sendNewChat()
    let saved = try XCTUnwrap(app.shell.firstInput)
    await app.checkFirstInput(retry: true)
    XCTAssertEqual(app.selectedThreadID, saved.request.threadID)
    let messages = try service.sentMessages()
    XCTAssertEqual(messages.map(\.clientEventId), [saved.message.id, saved.message.id])
    XCTAssertEqual(messages.map(\.cloudBrowserEnabled), [false, false])
    XCTAssertEqual(service.state.value.withLock { $0.accepted.count }, 1)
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

  func testGreetingSegmentationHandlesMultilingualScriptsHyphensAndPunctuationLosslessly() {
    let exactCases: [(String, [String])] = [
      (
        "What are we working on, Mia?",
        ["What ", "are ", "we ", "working ", "on, ", "Mia?"]
      ),
      (
        "Sur quoi travaillons-nous, Mia\u{00A0}?",
        ["Sur ", "quoi ", "travaillons-nous, ", "Mia\u{00A0}?"]
      ),
      (
        "¿Cuál es el plan, Mia?",
        ["¿Cuál ", "es ", "el ", "plan, ", "Mia?"]
      ),
      (
        "वापसी पर स्वागत है।",
        ["वापसी ", "पर ", "स्वागत ", "है।"]
      ),
      (
        "Welcome back, محمد.",
        ["Welcome ", "back, ", "محمد."]
      )
    ]
    for (input, expected) in exactCases {
      let pieces = NewChatGreetingSegments.ranges(in: input).map { String(input[$0]) }
      XCTAssertEqual(pieces, expected)
      XCTAssertEqual(pieces.joined(), input)
    }

    let zh = "今天有什么新想法，Mia？"
    let zhPieces = NewChatGreetingSegments.ranges(in: zh).map { String(zh[$0]) }
    XCTAssertGreaterThanOrEqual(zhPieces.count, 3)
    XCTAssertEqual(zhPieces.joined(), zh)
    XCTAssertFalse(zhPieces.contains("？"))

    let ja = "Miaさん、今日を実りある一日にしましょう。"
    let jaPieces = NewChatGreetingSegments.ranges(in: ja).map { String(ja[$0]) }
    XCTAssertGreaterThanOrEqual(jaPieces.count, 4)
    XCTAssertEqual(jaPieces.joined(), ja)
    XCTAssertFalse(jaPieces.contains("。"))

    let emojiOnly = "👋"
    let emojiPieces = NewChatGreetingSegments.ranges(in: emojiOnly).map { String(emojiOnly[$0]) }
    XCTAssertEqual(emojiPieces, [emojiOnly])
    XCTAssertTrue(NewChatGreetingSegments.ranges(in: "").isEmpty)
  }

  func testGreetingStaggerStepCapsTotalSpanForLongTaglines() {
    XCTAssertEqual(
      NewChatGreetingSegments.stepDuration(segmentCount: 1), OkouMotion.greetingWordStep)
    XCTAssertEqual(
      NewChatGreetingSegments.stepDuration(segmentCount: 8), OkouMotion.greetingWordStep)
    let tenStep = NewChatGreetingSegments.stepDuration(segmentCount: 10)
    XCTAssertLessThan(tenStep, OkouMotion.greetingWordStep)
    XCTAssertLessThanOrEqual(tenStep * 10, NewChatGreetingSegments.maxStaggerSpan + 0.0001)
  }
}

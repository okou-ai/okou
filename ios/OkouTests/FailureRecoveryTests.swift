import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class FailureRecoveryTests: XCTestCase {
  func testRunFailuresKeepPartialAnswersSeparateFromRecoveryInstructions() async throws {
    for (reason, title, instructions) in [
      (
        "google_account_verification_required", "Google account verification required",
        "Open Antigravity with the same Google account, complete verification, then try again."
      ),
      (
        "reconnect_required", "Reconnect your model account",
        "Open Settings > Models to reconnect or update your account, then try again."
      )
    ] {
      let fixture = FailureRecoveryFixture(reason: reason, error: title)
      let session = await fixture.open()
      defer { session.close() }
      let conversation = session.chat
      let rows = ConversationRowProjection(
        conversation: conversation, transcript: conversation.currentTranscript,
        window: conversation.currentWindow, isSending: conversation.isSending,
        models: conversation.modelSelection?.presentation
      ).rows
      XCTAssertTrue(rows.contains { $0.message?.text == "Already generated content." })
      let row = try XCTUnwrap(rows.first { $0.id == FailureRecoveryFixture.failureID })
      guard case .failure(_, let state, _, _) = row.content else {
        return XCTFail("Expected a recovery card for \(reason)")
      }
      let copy = AssistantFailureCopy.content(state)
      XCTAssertEqual(copy.title, title)
      XCTAssertEqual(copy.description, instructions)
    }
  }

  func testNewFailureAcceptsOneRetryBeforeTheAcceptedSendFinishesHistoryRefresh() async throws {
    let visible = Mutex(false)
    let fixture = FailureRecoveryFixture()
    let session = await fixture.open(isVisible: { visible.withLock { $0 } })
    defer { session.close() }
    let conversation = session.chat
    visible.withLock { $0 = true }
    let gate = HTTPResponseGate()
    let started = expectation(description: "Failed run rendered before mark-read completes")
    fixture.state.value.withLock {
      $0.failNextSend = true
      $0.markReadGate = gate
      $0.markReadRequested = { started.fulfill() }
    }
    let display = try conversation.graph.watch(conversation.window) {
      if let eventID = conversation.currentWindow.readEventID,
        eventID != FailureRecoveryFixture.failureID
      {
        conversation.didDisplayLatest(eventID)
      }
    }
    defer { XCTAssertNoThrow(try display.cancel()) }
    conversation.draft = "New request"
    let sending = Task { await conversation.send() }
    addTeardownBlock {
      sending.cancel()
      gate.open()
      await sending.value
    }
    await fulfillment(of: [started], timeout: 3)
    let failure = try XCTUnwrap(conversation.messages.last?.failure)
    XCTAssertFalse(conversation.failureState(failure).isBusy)
    XCTAssertTrue(conversation.failureState(failure).canSend)
    let recovery = Task { await conversation.recoverFailure(failure.id) }
    addTeardownBlock {
      recovery.cancel()
      gate.open()
      await recovery.value
    }
    try await waitForBusinessResult(watching: conversation) { conversation.isRecoveringFailure }
    gate.open()
    await sending.value
    await recovery.value

    let sends = try fixture.sent()
    XCTAssertEqual(sends.map(\.prompt), ["New request", "continue"])
    XCTAssertEqual(Set(sends.map(\.clientEventId)).count, 2)
    XCTAssertTrue(conversation.messages.contains { $0.role == .user && $0.text == "continue" })
  }

  func testRestartingAnUncertainContinuePreservesAnUnuploadedAttachmentDraft() async throws {
    let fixture = FailureRecoveryFixture()
    fixture.state.value.withLock {
      $0.sendStatus = 503
      $0.persistSend = false
    }
    let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let source = directory.appending(path: "notes.txt")
    let contents = Data("Unsent local attachment".utf8)
    try contents.write(to: source)
    let storage = ChatDraftStorage(
      scope: ChatCacheScope(
        apiBaseURL: fixture.http.baseURL, userID: "user", workspaceID: "workspace"),
      directory: directory)
    let firstSession = await fixture.open(draftStorage: storage)
    defer { firstSession.close() }
    let original = firstSession.chat
    original.attachmentDraft.importFiles([source])
    try await waitForBusinessResult(watching: original.composer) {
      original.attachmentDraft.items.contains { if case .failed = $0.state { true } else { false } }
    }
    let copy = try XCTUnwrap(original.attachmentDraft.items.first?.file.url)
    defer { try? FileManager.default.removeItem(at: copy.deletingLastPathComponent()) }
    XCTAssertNil(original.composer.value.draftUserMessage)
    await original.recoverFailure(FailureRecoveryFixture.failureID)
    let eventID = try XCTUnwrap(original.pending.first?.id)
    XCTAssertEqual(original.pending.first?.text, "continue")
    firstSession.close()
    let secondSession = await fixture.open(draftStorage: storage)
    defer { secondSession.close() }
    let restored = secondSession.chat
    XCTAssertEqual(restored.pending.first?.id, eventID)
    XCTAssertEqual(restored.attachmentDraft.items.count, 1)
    XCTAssertEqual(restored.attachmentDraft.items.first?.file.url, copy)
    XCTAssertTrue(FileManager.default.fileExists(atPath: copy.path))
    XCTAssertEqual(try Data(contentsOf: copy), contents)
    XCTAssertEqual(fixture.state.value.withLock { $0.sends.count }, 1)
  }

  func testUncertainStopChecksHistoryWithoutReplayingTheCommand() async throws {
    let fixture = FailureRecoveryFixture()
    _ = fixture.state.value.withLock { $0.rows.removeLast() }
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    XCTAssertEqual(conversation.history?.canStop, true)
    await conversation.stop()
    XCTAssertNotNil(conversation.stopIssue)
    XCTAssertEqual(conversation.currentTranscript.history?.canStop, false)
    XCTAssertNil(conversation.error)
    XCTAssertEqual(fixture.state.value.withLock { $0.stopWrites }, 1)
    await conversation.refresh()
    XCTAssertEqual(conversation.currentTranscript.history?.canStop, false)
    XCTAssertEqual(fixture.state.value.withLock { $0.stopWrites }, 1)
    fixture.state.value.withLock {
      $0.rows.append(FailureRecoveryFixture.row(3, type: "run.cancelled", payload: "null"))
    }
    await conversation.refresh()
    XCTAssertNil(conversation.stopIssue)
    XCTAssertEqual(conversation.history?.canStop, false)
    XCTAssertEqual(fixture.state.value.withLock { $0.stopWrites }, 1)
  }

  func testRetryKeepsThePendingMessageIdentitySeparateFromTheCurrentDraft() async throws {
    for isRecovery in [false, true] {
      let fixture = FailureRecoveryFixture()
      fixture.state.value.withLock {
        $0.sendStatus = isRecovery ? 503 : 403
        $0.persistSend = false
      }
      let session = await fixture.open()
      defer { session.close() }
      let chat = session.chat
      let draft = "A separate unsent draft"
      let message = isRecovery ? "continue" : "Keep this message"
      if isRecovery {
        chat.draft = draft
        await chat.recoverFailure(FailureRecoveryFixture.failureID)
        let failure = try XCTUnwrap(
          chat.messages.first { $0.id == FailureRecoveryFixture.failureID }?.failure)
        XCTAssertFalse(chat.failureState(failure).isCurrent)
      } else {
        chat.draft = message
        await chat.send()
        XCTAssertNil(chat.error)
        chat.draft = draft
      }
      let pending = try XCTUnwrap(chat.pending.first)
      XCTAssertEqual(pending.text, message)
      let notice = chat.deliveryFailureText(pending.id)
      if isRecovery {
        XCTAssertTrue(pending.needsRetry)
        XCTAssertEqual(notice, "Delivery not confirmed")
      } else {
        XCTAssertTrue(notice.hasPrefix("Message not sent."))
      }
      XCTAssertEqual(try fixture.sent().map(\.clientEventId), [pending.id])
      fixture.state.value.withLock {
        $0.sendStatus = 201
        $0.persistSend = true
      }
      await chat.retry(pending)
      XCTAssertTrue(chat.pending.isEmpty)
      XCTAssertEqual(chat.draft, draft)
      let attempts = try fixture.sent()
      XCTAssertEqual(attempts.map(\.clientEventId), [pending.id, pending.id])
      XCTAssertEqual(attempts.map(\.prompt), [message, message])
    }
  }

  func testHTTPFailureFactsSurviveSQLiteReplay() async throws {
    let fixture = FailureRecoveryFixture(reason: "provider_image_too_large", error: "Image limit")
    let cacheDirectory = CacheTestDirectory(owner: self)
    let scope = ChatCacheScope(
      apiBaseURL: fixture.http.baseURL, userID: "user", workspaceID: "workspace")
    let session = await fixture.open(
      cache: cacheDirectory.cache(scope: scope))
    XCTAssertEqual(session.chat.messages.last?.failure?.reason, "provider_image_too_large")
    session.close()
    let restarted = ChatSync(
      client: fixture.http.client, cache: cacheDirectory.cache(scope: scope))
    let history = await restarted.cachedHistory(threadID: ModelHTTPFixtures.threadID)
    let failure = try XCTUnwrap(history?.messages.last?.failure)
    XCTAssertEqual(failure.reason, "provider_image_too_large")
    XCTAssertEqual(history?.latestFailureID, failure.id)
    XCTAssertEqual(failure.recovery(personalFramework: .codex).kind, .inputTooLarge)
    XCTAssertFalse(failure.recovery(personalFramework: .codex).canRetry)
  }
}

@MainActor
final class FailureRecoveryAccountTests: XCTestCase {
  func testModelSaveAndUncertainWriteBlockRecoveryUntilReadbackConfirmsTheChoice() async throws {
    let fixture = FailureRecoveryFixture()
    let workspace = fixture.http.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    await workspace.modelStore.refresh()
    await workspace.refresh([.threadList])
    workspace.selectedThreadID = ModelHTTPFixtures.threadID
    let conversation = try XCTUnwrap(workspace.selectedConversation)
    await conversation.modelSelection?.open()
    await conversation.refresh()
    let failure = try XCTUnwrap(conversation.messages.last?.failure)
    let oldReadGate = HTTPResponseGate()
    let oldReadStarted = expectation(description: "Thread read captured before local model write")
    fixture.state.value.withLock {
      $0.threadEvents = [
        FailureRecoveryFixture.threadEvent(
          1, kind: "model_selection_updated", fields: #""selectedModel":null"#)
      ]
      $0.threadEventsGate = oldReadGate
      $0.threadEventsRequested = { oldReadStarted.fulfill() }
    }
    let oldRead = Task { await workspace.refresh([.threadList]) }
    addTeardownBlock {
      oldRead.cancel()
      oldReadGate.open()
      await oldRead.value
    }
    await fulfillment(of: [oldReadStarted], timeout: 3)
    let gate = HTTPResponseGate()
    let started = expectation(description: "Model switch reached the HTTP boundary")
    fixture.state.value.withLock {
      $0.loseModelSaveResponse = true
      $0.modelSaveGate = gate
      $0.modelSaveRequested = { started.fulfill() }
    }
    let saving = Task { await conversation.modelSelection?.choose(model: "claude-model") }
    addTeardownBlock {
      saving.cancel()
      gate.open()
      await saving.value
    }
    await fulfillment(of: [started], timeout: 3)
    await conversation.recoverFailure(failure.id)
    XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })

    gate.open()
    await saving.value
    XCTAssertEqual(conversation.modelSelection?.selection.model, "claude-model")
    XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })
    oldReadGate.open()
    await oldRead.value
    // An unrelated list update must not replace the acknowledged local choice
    // with the older selection still present in the thread projection.
    fixture.state.value.withLock {
      $0.threadEvents.append(
        FailureRecoveryFixture.threadEvent(2, kind: "renamed", fields: #""title":"Renamed""#))
    }
    await workspace.refresh([.threadList])
    XCTAssertEqual(conversation.modelSelection?.selection.model, "claude-model")
    await conversation.recoverFailure(failure.id)
    let sends = fixture.state.value.withLock { $0.sends }
    XCTAssertEqual(sends.count, 1)
    let data = try XCTUnwrap(sends.first)
    let body = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    XCTAssertNil(body["model"])
    XCTAssertTrue(conversation.messages.contains { $0.role == .user && $0.text == "continue" })
  }

  func testNoCreditOrResetFailureNeverContinuesAndCanBeRetried() async throws {
    for outcome in ["noCredit", "failure"] {
      let fixture = FailureRecoveryFixture(
        reason: "usage_limit", error: "You've hit your usage limit")
      let session = await fixture.open()
      defer { session.close() }
      let conversation = session.chat
      let failure = try XCTUnwrap(conversation.messages.last?.failure)
      let ready = await conversation.readFailureState(failure)
      XCTAssertEqual(ready.resetAccountID, ModelHTTPFixtures.accountID)
      fixture.state.value.withLock { $0.resetOutcome = outcome }
      await conversation.recoverFailure(failure.id, resetUsage: true)
      XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })
      XCTAssertFalse(conversation.isRecoveringFailure)
      XCTAssertTrue(conversation.failureState(failure).isCurrent)
      fixture.state.value.withLock { $0.resetOutcome = "reset" }
      await conversation.recoverFailure(failure.id, resetUsage: true)
      XCTAssertEqual(fixture.state.value.withLock { $0.sends.count }, 1)
      let keys = fixture.state.value.withLock { $0.resetKeys }
      XCTAssertEqual(keys.count, 2)
      XCTAssertEqual(Set(keys).count, outcome == "failure" ? 1 : 2)
    }
  }

  func testOnlyCurrentMatchingAccountProvidesResetWindows() async throws {
    let fixture = FailureRecoveryFixture(
      reason: "usage_limit", error: "You've hit your usage limit")
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    let failure = try XCTUnwrap(conversation.messages.last?.failure)
    let ready = await conversation.readFailureState(failure)
    XCTAssertEqual(ready.accountLabel, "sample@example.invalid")
    XCTAssertEqual(ready.resetDetails.count, 1)
    fixture.state.value.withLock { $0.model = "claude-model" }
    await conversation.modelSelection?.refresh()
    XCTAssertNil(conversation.failureState(failure).accountLabel)
    XCTAssertNil(conversation.failureState(failure).resetAccountID)
    XCTAssertTrue(conversation.failureState(failure).resetDetails.isEmpty)
    await conversation.recoverFailure(failure.id, resetUsage: true)
    XCTAssertTrue(fixture.state.value.withLock { $0.resetKeys.isEmpty && $0.sends.isEmpty })
  }

  func testDoubleTapAndLeavingDetailFenceLateResetCompletion() async throws {
    let fixture = FailureRecoveryFixture(
      reason: "usage_limit", error: "You've hit your usage limit")
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    let owner = UUID()
    conversation.setDetailVisible(true, owner: owner)
    let gate = HTTPResponseGate()
    defer { gate.open() }
    let resetRequested = expectation(description: "Reset request reached the HTTP boundary")
    fixture.state.value.withLock {
      $0.resetGate = gate
      $0.resetRequested = { resetRequested.fulfill() }
    }
    let first = Task {
      await conversation.recoverFailure(FailureRecoveryFixture.failureID, resetUsage: true)
    }
    addTeardownBlock {
      first.cancel()
      gate.open()
      await first.value
    }
    await fulfillment(of: [resetRequested], timeout: 3)
    await conversation.recoverFailure(FailureRecoveryFixture.failureID, resetUsage: true)
    XCTAssertEqual(fixture.state.value.withLock { $0.resetKeys.count }, 1)
    conversation.setDetailVisible(false, owner: owner)
    gate.open()
    await first.value
    XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })
    XCTAssertFalse(conversation.isRecoveringFailure)
  }

  func testReadRetryAfterConfirmedResetDoesNotSpendAgainOrContinueAutomatically() async throws {
    let fixture = FailureRecoveryFixture(reason: "usage_limit", error: "Usage limit")
    let session = await fixture.open()
    defer { session.close() }
    let conversation = session.chat
    fixture.state.value.withLock { $0.accountStatusAfterReset = 500 }
    await conversation.recoverFailure(FailureRecoveryFixture.failureID, resetUsage: true)
    XCTAssertEqual(fixture.state.value.withLock { $0.resetKeys.count }, 1)
    XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })
    fixture.state.value.withLock {
      $0.accountStatus = 200
      $0.accountStatusAfterReset = nil
    }
    await conversation.refreshFailureAccounts()
    XCTAssertEqual(fixture.state.value.withLock { $0.resetKeys.count }, 1)
    XCTAssertTrue(fixture.state.value.withLock { $0.sends.isEmpty })
    await conversation.recoverFailure(FailureRecoveryFixture.failureID, resetUsage: true)
    XCTAssertEqual(fixture.state.value.withLock { $0.resetKeys.count }, 1)
    XCTAssertEqual(fixture.state.value.withLock { $0.sends.count }, 1)
    XCTAssertTrue(conversation.messages.contains { $0.role == .user && $0.text == "continue" })
  }
}

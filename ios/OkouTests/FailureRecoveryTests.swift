import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class FailureRecoveryTests: XCTestCase {
  func testNewFailureAcceptsOneRetryBeforeTheAcceptedSendFinishesHistoryRefresh() async throws {
    var visible = false
    let fixture = FailureRecoveryFixture()
    let (conversation, models) = await fixture.conversation(isVisible: { visible })
    defer {
      conversation.close()
      models.close()
    }
    visible = true
    let gate = HTTPResponseGate()
    let started = expectation(description: "Failed run rendered before mark-read completes")
    fixture.state.value.withLock {
      $0.failNextSend = true
      $0.markReadGate = gate
      $0.markReadRequested = { started.fulfill() }
    }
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

    let sends = fixture.state.value.withLock { $0.sends }
    XCTAssertEqual(sends.count, 2)
    let data = try XCTUnwrap(sends.last)
    let body = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    XCTAssertEqual(body["prompt"] as? String, "continue")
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
    let (original, models) = await fixture.conversation(draftStorage: storage)
    defer {
      original.close()
      models.close()
    }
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
    original.close()
    models.close()
    let (restored, restoredModels) = await fixture.conversation(draftStorage: storage)
    defer {
      restored.close()
      restoredModels.close()
    }
    XCTAssertEqual(restored.pending.first?.id, eventID)
    XCTAssertEqual(restored.attachmentDraft.items.count, 1)
    XCTAssertEqual(restored.attachmentDraft.items.first?.file.url, copy)
    XCTAssertTrue(FileManager.default.fileExists(atPath: copy.path))
    XCTAssertEqual(try Data(contentsOf: copy), contents)
    XCTAssertEqual(fixture.state.value.withLock { $0.sends.count }, 1)
  }

  func testUncertainStopChecksHistoryWithoutReplayingTheCommand() async throws {
    let fixture = FailureRecoveryFixture()
    fixture.state.value.withLock {
      $0.rows.removeLast()
    }
    let (conversation, models) = await fixture.conversation()
    defer {
      conversation.close()
      models.close()
    }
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

  func testRejectedSendRetainsItsMessageAndIdentityForExplicitRecovery() async throws {
    let fixture = FailureRecoveryFixture()
    fixture.state.value.withLock {
      $0.sendStatus = 403
      $0.persistSend = false
    }
    let (conversation, models) = await fixture.conversation()
    defer {
      conversation.close()
      models.close()
    }
    conversation.draft = "Keep this message"
    await conversation.send()
    let pending = try XCTUnwrap(conversation.pending.first)
    XCTAssertEqual(pending.text, "Keep this message")
    XCTAssertTrue(conversation.deliveryFailureText(pending.id).hasPrefix("Message not sent."))
    XCTAssertNil(conversation.error, "The failed message owns its recovery")
    conversation.draft = "A separate unsent draft"
    fixture.state.value.withLock {
      $0.sendStatus = 200
      $0.persistSend = true
    }
    await conversation.retry(pending)
    XCTAssertTrue(conversation.pending.isEmpty)
    XCTAssertEqual(conversation.draft, "A separate unsent draft")
    let bodies = try fixture.state.value.withLock { $0.sends }.map {
      try XCTUnwrap(JSONSerialization.jsonObject(with: $0) as? [String: Any])
    }
    XCTAssertEqual(bodies.count, 2)
    XCTAssertEqual(bodies[0]["clientEventId"] as? String, bodies[1]["clientEventId"] as? String)
  }

  func testUncertainContinueReconcilesBeforeReusingItsClientIdentity() async throws {
    let fixture = FailureRecoveryFixture()
    fixture.state.value.withLock {
      $0.sendStatus = 503
      $0.persistSend = false
    }
    let (conversation, models) = await fixture.conversation()
    defer {
      conversation.close()
      models.close()
    }
    conversation.draft = "Retain this draft"
    await conversation.recoverFailure(FailureRecoveryFixture.failureID)
    let pending = try XCTUnwrap(conversation.pending.first)
    XCTAssertEqual(pending.text, "continue")
    XCTAssertTrue(pending.needsRetry)
    XCTAssertEqual(conversation.deliveryFailureText(pending.id), "Delivery not confirmed")
    let failure = try XCTUnwrap(
      conversation.messages.first { $0.id == FailureRecoveryFixture.failureID }?.failure)
    XCTAssertFalse(conversation.failureState(failure).isCurrent)
    fixture.state.value.withLock {
      $0.sendStatus = 200
      $0.persistSend = true
    }
    await conversation.retry(pending)
    XCTAssertTrue(conversation.pending.isEmpty)
    let bodies = try fixture.state.value.withLock { $0.sends }.map {
      try XCTUnwrap(JSONSerialization.jsonObject(with: $0) as? [String: Any])
    }
    XCTAssertEqual(bodies.count, 2)
    XCTAssertEqual(bodies[0]["clientEventId"] as? String, bodies[1]["clientEventId"] as? String)
    XCTAssertEqual(conversation.draft, "Retain this draft")
  }

  func testHTTPFailureFactsSurviveSQLiteReplay() async throws {
    let fixture = FailureRecoveryFixture(reason: "provider_image_too_large", error: "Image limit")
    let cacheDirectory = CacheTestDirectory(owner: self)
    let scope = ChatCacheScope(
      apiBaseURL: fixture.http.baseURL, userID: "user", workspaceID: "workspace")
    let (conversation, models) = await fixture.conversation(
      cache: cacheDirectory.cache(scope: scope))
    defer {
      conversation.close()
      models.close()
    }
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
    let workspace = WorkspaceStore(client: fixture.http.client, webURL: fixture.http.baseURL)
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
      $0.modelSaveStatus = 503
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
      let (conversation, models) = await fixture.conversation()
      defer {
        conversation.close()
        models.close()
      }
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
    let (conversation, models) = await fixture.conversation()
    defer {
      conversation.close()
      models.close()
    }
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
    let (conversation, models) = await fixture.conversation()
    defer {
      conversation.close()
      models.close()
    }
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
    let (conversation, models) = await fixture.conversation()
    defer {
      conversation.close()
      models.close()
    }
    fixture.state.value.withLock { $0.accountStatusAfterReset = 503 }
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

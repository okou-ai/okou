import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class DraftDecisionTests: XCTestCase {
  private func note(_ text: String) -> ComposerDraft {
    var doc = ChatDraftDocument()
    doc.replaceText(text)
    return ComposerDraft(document: doc)
  }

  func testReopeningAfterOfflineEditingCanRecoverAndPublishTheExactText() async throws {
    let server = DraftServer()
    server.setOffline(true)
    let phone = server.composer(storage: server.storage())
    phone.text = "draft\n第二行"
    await phone.synchronize()
    XCTAssertNotNil(phone.syncWarning)
    phone.close()
    server.setOffline(false)
    let next = server.composer(storage: server.storage())
    defer { next.close() }
    XCTAssertEqual(next.text, "draft\n第二行")
    await next.synchronize()
    let confirmed = try await server.readBack()
    XCTAssertEqual(confirmed.draftUserMessage?.text, next.text)
    XCTAssertNil(next.syncWarning)
  }

  func testTypingDuringTheFirstReadCannotBeReplacedByAStaleResponse() async throws {
    let read = DraftRequest(expectation(description: "Draft read started"))
    let server = DraftServer(remote: note("previous"), onRead: { await read.intercept() })
    let editor = server.composer()
    defer {
      read.release()
      editor.close()
    }
    editor.requestSync()
    await fulfillment(of: [read.sent], timeout: 3)
    editor.text = "in progress"
    read.release()
    await editor.synchronize()
    XCTAssertEqual(editor.text, "in progress")
    XCTAssertEqual(server.remote.draftUserMessage?.text, "in progress")
  }

  func testConflictingEditsBlockSendUntilTheUserChoosesTheRemoteCopy() async throws {
    let server = DraftServer(remote: note("start"))
    let editor = server.composer(storage: server.storage())
    defer { editor.close() }
    await editor.synchronize()
    editor.text = "mine"
    server.remote = note("other device")
    await editor.synchronize()
    XCTAssertEqual(editor.conflictingRemote, server.remote)
    XCTAssertFalse(editor.canSend)
    editor.useRemote()
    XCTAssertEqual(editor.text, "other device")
    XCTAssertTrue(editor.canSend)
    XCTAssertEqual(server.state.value.withLock { $0.writes }, 0)
  }

  func testKeepingTheDeviceEditReplacesOnlyTheConflictThatWasReviewed() async throws {
    let server = DraftServer(remote: note("first"))
    let editor = server.composer()
    defer { editor.close() }
    await editor.synchronize()
    editor.text = "mine"
    server.remote = note("second")
    await editor.synchronize()
    XCTAssertNotNil(editor.conflictingRemote)
    editor.keepLocal()
    server.remote = note("third")
    await editor.synchronize()
    XCTAssertEqual(editor.conflictingRemote?.draftUserMessage?.text, "third")
    XCTAssertEqual(editor.text, "mine")
    XCTAssertEqual(server.state.value.withLock { $0.writes }, 0)
  }

  func testAnEarlierSendFromTheWebRetiresTheOldOfflineEditingBase() async throws {
    let server = DraftServer(remote: try liveDraft("common", revision: 3))
    let editor = server.composer(storage: server.storage())
    defer { editor.close() }
    await editor.synchronize()
    editor.text = "unpublished"
    server.remote = try liveDraft("next", revision: 1, epoch: 1, marker: "b")
    await editor.synchronize()
    XCTAssertEqual(editor.conflictingRemote?.sync?.epoch, 1)
    XCTAssertEqual(editor.text, "unpublished")
    XCTAssertFalse(editor.canSend)
    XCTAssertTrue(server.state.value.withLock { $0.paths.allSatisfy { $0.hasPrefix("GET ") } })
  }

  func testRealtimeRecoveryFindsTheEditMissedDuringDisconnection() async throws {
    let server = DraftServer(remote: try liveDraft("v1", revision: 1))
    let editor = server.composer()
    defer { editor.close() }
    await editor.synchronize()
    let id = editor.editorGeneration
    server.remote = try liveDraft("v3", revision: 3, marker: "c")
    editor.recoverDraftSubscription()
    try await waitForBusinessResult(watching: editor) { editor.text == "v3" }
    XCTAssertEqual(editor.editorGeneration, id)
    XCTAssertNil(editor.conflictingRemote)
  }

  func testAServerMergeReceiptTriggersAReadOfTheCanonicalDocument() async throws {
    let merged = try liveDraft("shared result", revision: 5, marker: "c")
    let base = try liveDraft("base", revision: 3)
    let server = DraftServer(
      remote: base,
      onCommit: { draft, sent in
        XCTAssertFalse(sent)
        XCTAssertEqual(draft.draftUserMessage?.text, "local")
        XCTAssertEqual(draft.sync, base.sync)
        return try draftReceipt(merged, refresh: true)
      })
    let editor = server.composer()
    defer { editor.close() }
    await editor.synchronize()
    editor.text = "local"
    server.remote = merged
    await editor.synchronize()
    XCTAssertEqual(editor.text, "shared result")
    XCTAssertEqual(
      server.state.value.withLock { $0.paths.map { $0.prefix(3) }.suffix(2) }, ["PUT", "GET"])
  }

  func testClosingBeforeTheReadCompletesPreventsAnyPostLogoutWrite() async throws {
    let read = DraftRequest(expectation(description: "Read in flight"))
    let server = DraftServer(onRead: { await read.intercept() })
    let editor = server.composer()
    defer { read.release() }
    editor.text = "private"
    let job = Task { await editor.synchronize() }
    await fulfillment(of: [read.sent], timeout: 3)
    editor.close()
    read.release()
    await job.value
    XCTAssertEqual(server.state.value.withLock { $0.writes }, 0)
    XCTAssertNil(server.remote.draftUserMessage)
  }

  func testResumingAfterTheAppWasBackgroundedFlushesPendingChanges() async throws {
    let server = DraftServer()
    let editor = server.composer(storage: server.storage())
    defer { editor.close() }
    editor.setScenePhase(.background)
    editor.text = "saved locally"
    await editor.synchronize()
    XCTAssertTrue(server.state.value.withLock { $0.paths.isEmpty })
    editor.setScenePhase(.active)
    await editor.synchronize()
    XCTAssertEqual(server.remote.draftUserMessage?.text, "saved locally")
    XCTAssertEqual(server.state.value.withLock { $0.writes }, 1)
  }

  func testUnreadableLocalStateMustBeClearedExplicitlyBeforeSendingAgain() async throws {
    let server = DraftServer()
    let disk = server.storage()
    try disk.save("incompatible", key: ChatDraftTarget.workspace.key)
    let editor = server.composer(storage: disk)
    defer { editor.close() }
    XCTAssertTrue(editor.hasLocalFailure)
    XCTAssertFalse(editor.canSend)
    await editor.synchronize()
    XCTAssertTrue(server.state.value.withLock { $0.paths.isEmpty })
    editor.clear()
    editor.text = "replacement"
    await editor.synchronize()
    XCTAssertTrue(editor.canSend)
    XCTAssertEqual(server.remote.draftUserMessage?.text, "replacement")
  }

  func testSuggestionKeepsAnUnsentPersonalNoteBelowThePrompt() async throws {
    let server = DraftServer()
    let editor = server.composer()
    defer { editor.close() }
    editor.text = "use the blue version"
    try await editor.prependSuggestion(note("prepare a summary"))
    XCTAssertEqual(editor.text, "prepare a summary\n\nuse the blue version")
    await editor.synchronize()
    XCTAssertEqual(server.remote.draftUserMessage?.text, editor.text)
  }

  func testSuggestionWithAMissingFileLeavesTheCurrentDraftUntouched() async throws {
    let server = DraftServer()
    let editor = server.composer()
    defer { editor.close() }
    editor.text = "keep me"
    let file = MessageJSON.object(["type": .string("file"), "fileId": .string(storeEventID(4))])
    do {
      try await editor.prependSuggestion(ComposerDraft(document: .init(parts: [file])))
      XCTFail("Unresolved file accepted")
    } catch ChatError.composerUnavailable { XCTAssertEqual(editor.text, "keep me") }
    XCTAssertFalse(editor.attachments.hasAttachments)
  }

  func testMovingTheNewChatDraftDoesNotLeaveAPhantomSecondCopy() async throws {
    let server = DraftServer()
    let source = server.composer(storage: server.storage())
    let destination = server.composer(storage: server.storage(), target: .thread(draftThreadID))
    source.text = "assigned"
    source.move(to: destination)
    source.close()
    destination.close()
    let unassigned = server.composer(storage: server.storage())
    let restored = server.composer(storage: server.storage(), target: .thread(draftThreadID))
    defer {
      unassigned.close()
      restored.close()
    }
    XCTAssertFalse(unassigned.hasContent)
    XCTAssertEqual(restored.text, "assigned")
  }
}

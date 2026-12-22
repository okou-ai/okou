import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@testable import Okou

@MainActor
final class RealtimeComposerDraftTests: XCTestCase {
  func testLateEchoAndOlderVersionDoNotHideADifferentBranchOrLegacyChange() async throws {
    let initial = try liveDraft("Start", revision: 1)
    let saved = try liveDraft("Mobile", revision: 2)
    let next = try liveDraft("Another edit", revision: 3)
    let continued = expectation(description: "The next local edit used the confirmed snapshot")
    let server = DraftServer(
      remote: initial,
      onCommit: { draft, sent in
        XCTAssertFalse(sent)
        if draft.draftUserMessage == next.draftUserMessage {
          XCTAssertEqual(draft.sync, saved.sync)
          continued.fulfill()
          return try draftReceipt(next)
        }
        XCTAssertEqual(draft.sync, initial.sync)
        XCTAssertEqual(draft.draftUserMessage, saved.draftUserMessage)
        return try draftReceipt(saved)
      })
    let composer = server.composer(target: .thread(draftThreadID))
    defer { composer.close() }
    await composer.synchronize()
    composer.text = "Mobile"
    await composer.synchronize()
    let before = server.state.value.withLock { $0.paths }
    composer.remoteDraftChanged(try version(saved))
    composer.remoteDraftChanged(try version(initial))
    composer.text = "Another edit"
    await fulfillment(of: [continued], timeout: 3)
    let path = "/api/chat-threads/\(draftThreadID)/composer-draft"
    let writes = before + ["PUT " + path]
    XCTAssertEqual(server.state.value.withLock { $0.paths }, writes)
    let merged = try liveDraft("Mobile and Web", revision: 3, marker: "b")
    server.remote = merged
    composer.remoteDraftChanged(try version(merged))
    try await waitForBusinessResult(watching: composer) { composer.text == "Mobile and Web" }
    let read = "GET " + path
    XCTAssertEqual(server.state.value.withLock { $0.paths }, writes + [read])
    server.remote = try liveDraft("Older client", revision: 4)
    composer.remoteDraftChanged(nil)
    try await waitForBusinessResult(watching: composer) { composer.text == "Older client" }
    XCTAssertEqual(server.state.value.withLock { $0.paths }, writes + [read, read])
  }

  func testMergedReceiptRequiresReadEvenWithoutNotification() async throws {
    let initial = try liveDraft("Tennis", revision: 1)
    let web = try liveDraft("Tennis?", revision: 2)
    let branch = try liveDraft("Saturday Tennis", revision: 3)
    let merged = try liveDraft("Saturday Tennis?", revision: 3, marker: "b")
    let saving = DraftRequest(expectation(description: "Write against the displayed draft"))
    let server = DraftServer(
      remote: initial,
      onCommit: { draft, _ in
        XCTAssertEqual(draft.sync, initial.sync)
        XCTAssertEqual(draft.draftUserMessage, branch.draftUserMessage)
        await saving.intercept()
        return try draftReceipt(branch, refresh: true)
      })
    let composer = server.composer()
    defer { composer.close() }
    await composer.synchronize()
    server.remote = web
    composer.text = "Saturday Tennis"
    let write = Task { await composer.synchronize() }
    defer {
      saving.release()
      write.cancel()
      await write.value
    }
    await fulfillment(of: [saving.sent], timeout: 3)
    server.remote = merged
    saving.release()
    await write.value
    XCTAssertEqual(composer.text, "Saturday Tennis?")
    XCTAssertNil(composer.conflictingRemote)
  }

  func testWebSendRetiresTheOldDraftEvenWhenTheRejectedReceiptMatchesTheNotice() async throws {
    try await exerciseWebSend(keepTyping: false)
    try await exerciseWebSend(keepTyping: true)
  }

  func testRejectedSendClearCannotRebaseNewTypingOntoAnotherDevicesNextDraft() async throws {
    let initial = try liveDraft("Sent", revision: 1)
    let next = try liveDraft("New Web draft", revision: 3, epoch: 1)
    let server = DraftServer(
      remote: initial,
      onCommit: { draft, sent in
        XCTAssertTrue(sent)
        XCTAssertNil(draft.draftUserMessage)
        XCTAssertEqual(draft.sync, initial.sync)
        return try draftReceipt(next, refresh: true)
      })
    let composer = server.composer()
    defer { composer.close() }
    await composer.synchronize()
    composer.beginDraftSubmission()
    composer.clear()
    composer.text = "Next mobile draft"
    server.remote = next
    await composer.finishDraftSubmission(accepted: true)
    try await waitForBusinessResult(watching: composer) { composer.conflictingRemote == next }
    XCTAssertEqual(composer.text, "Next mobile draft")
    XCTAssertFalse(composer.canSend)
    let path = "/api/chat-drafts/composer"
    XCTAssertEqual(
      server.state.value.withLock { $0.paths }, ["GET " + path, "PUT " + path, "GET " + path])
  }

  private func exerciseWebSend(keepTyping: Bool) async throws {
    let initial = try liveDraft("Old draft", revision: 1)
    let next = try liveDraft("Next Web draft", revision: 3, epoch: 1)
    let saving = DraftRequest(expectation(description: "Old epoch autosave"))
    let server = DraftServer(
      remote: initial,
      onCommit: { draft, _ in
        XCTAssertEqual(draft.sync, initial.sync)
        XCTAssertEqual(draft.draftUserMessage?.text, "Old draft edited")
        await saving.intercept()
        return try draftReceipt(next, refresh: true)
      })
    let composer = server.composer(storage: server.storage())
    defer { composer.close() }
    await composer.synchronize()
    composer.text = "Old draft edited"
    let write = Task { await composer.synchronize() }
    defer {
      saving.release()
      write.cancel()
      await write.value
    }
    await fulfillment(of: [saving.sent], timeout: 3)
    server.remote = next
    composer.remoteDraftChanged(try version(next))
    if keepTyping { composer.text = "Old draft edited!" }
    saving.release()
    await write.value
    XCTAssertEqual(server.state.value.withLock { $0.paths.filter { $0.hasPrefix("PUT") }.count }, 1)
    if !keepTyping {
      XCTAssertEqual(composer.text, "Next Web draft")
      XCTAssertNil(composer.conflictingRemote)
      return
    }
    XCTAssertEqual(composer.text, "Old draft edited!")
    XCTAssertFalse(composer.canSend)
    XCTAssertEqual(composer.conflictingRemote, next)
    composer.close()
    let reopened = server.composer(storage: server.storage())
    defer { reopened.close() }
    await reopened.synchronize()
    XCTAssertEqual(reopened.text, "Old draft edited!")
    XCTAssertEqual(reopened.conflictingRemote, next)
    reopened.useRemote()
    XCTAssertEqual(reopened.text, "Next Web draft")
    XCTAssertNil(reopened.conflictingRemote)
    XCTAssertEqual(server.state.value.withLock { $0.paths.filter { $0.hasPrefix("PUT") }.count }, 1)
  }

  private func version(_ draft: ComposerDraft) throws -> DraftVersion {
    let sync = try XCTUnwrap(draft.sync)
    return DraftVersion(epoch: sync.epoch, revision: sync.revision, signature: sync.signature)
  }
}

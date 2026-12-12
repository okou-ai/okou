import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ComposerDraftTests: XCTestCase {
  func testUnreadableDeviceDraftIsNotReplacedByAnEmptyDefault() async throws {
    let server = DraftServer()
    let storage = server.storage()
    let key = ChatDraftTarget.workspace.key
    try storage.save("unreadable draft record", key: key)
    let composer = server.composer(storage: storage)
    XCTAssertNotNil(composer.error)
    XCTAssertFalse(composer.canSend)
    await composer.synchronize()
    composer.text = "New input remains in memory"
    composer.close()
    XCTAssertEqual(try storage.load(key, as: String.self), "unreadable draft record")
    XCTAssertTrue(server.state.value.withLock { $0.paths.isEmpty })
  }

  func testRemoteMetadataCannotOwnOrRemoveADeviceFile() async throws {
    let server = DraftServer()
    let source = server.directory.appendingPathComponent("provider-file.txt")
    try Data("Keep provider-owned bytes".utf8).write(to: source)
    var remote = try richDraft()
    let file = try XCTUnwrap(remote.draftAttachments?.first?.attachment)
    remote.draftAttachments = [.init(attachment: file, url: source.absoluteString)]
    server.state.value.withLock { $0.remote = remote }
    let composer = server.composer()
    await composer.synchronize()
    XCTAssertFalse(composer.canSend)
    XCTAssertNotNil(composer.attachments.error)
    composer.clear()
    composer.close()
    XCTAssertTrue(FileManager.default.fileExists(atPath: source.path))
  }

  func testRestartRestoresTextUploadedFilesAndRichDocumentWithoutCreatingAThread() async throws {
    let server = DraftServer(remote: try richDraft())
    let storage = server.storage()
    let first = server.composer(storage: storage)
    defer { first.close() }
    await first.synchronize()
    try await waitForBusinessResult(watching: first) { first.attachments.isReady }
    XCTAssertEqual(first.text, "Review this ")
    XCTAssertEqual(first.contextLabels, ["Plan"])
    first.text = "Review this carefully"
    await first.synchronize()
    let saved = server.state.value.withLock { $0.remote }
    XCTAssertEqual(
      saved.draftUserMessage?.parts.filter { $0["type"]?.string != "text" },
      try richDraft().draftUserMessage?.parts.filter { $0["type"]?.string != "text" })
    first.close()
    let reopened = server.composer(storage: storage)
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Review this carefully")
    try await waitForBusinessResult(watching: reopened) { reopened.attachments.isReady }
    XCTAssertEqual(reopened.attachments.uploaded.first?.id, "file")
    XCTAssertEqual(reopened.value, saved)
    XCTAssertTrue(server.state.value.withLock { $0.paths.allSatisfy { !$0.contains("POST") } })
  }

  func testTypingDuringLateRemoteLoadKeepsLocalInputAndClearCannotResurrectRemote() async throws {
    for clear in [false, true] {
      let gate = HTTPResponseGate()
      let started = expectation(description: "Draft request started")
      let server = DraftServer(
        remote: textDraft("Remote"),
        onRead: {
          started.fulfill()
          await gate.wait()
        })
      let composer = server.composer()
      defer {
        composer.close()
        gate.open()
      }
      let loading = Task { await composer.synchronize() }
      await fulfillment(of: [started], timeout: 2)
      composer.text = "Local typing"
      if clear { composer.clear() }
      gate.open()
      await loading.value
      XCTAssertEqual(composer.text, clear ? "" : "Local typing")
      XCTAssertEqual(
        server.state.value.withLock { $0.remote.draftUserMessage?.text ?? "" }, composer.text)
    }
  }

  func testOldSaveResponseCannotReplaceNewInputAndClearsAreSerializedAfterWrites() async throws {
    let saving = expectation(description: "Save is in flight")
    let gate = HTTPResponseGate()
    let server = DraftServer(onWrite: { index in
      if index == 1 {
        saving.fulfill()
        await gate.wait()
      }
    })
    let composer = server.composer()
    defer {
      composer.close()
      gate.open()
    }
    await composer.synchronize()
    composer.text = "Older save"
    let task = Task { await composer.synchronize() }
    await fulfillment(of: [saving], timeout: 2)
    composer.text = "New input"
    composer.clear()
    composer.text = "Final input"
    gate.open()
    await task.value
    XCTAssertEqual(composer.text, "Final input")
    XCTAssertEqual(server.state.value.withLock { $0.remote.draftUserMessage?.text }, "Final input")
    composer.clear()
    await composer.synchronize()
    XCTAssertEqual(server.state.value.withLock { $0.remote }, ComposerDraft())
  }

  func testOfflineReopenSynchronizesLocalDraftAndDetectsOtherDeviceChanges() async throws {
    let server = DraftServer()
    let storage = server.storage()
    let composer = server.composer(storage: storage)
    await composer.synchronize()
    server.state.value.withLock { $0.networkError = .notConnectedToInternet }
    composer.text = "Local offline draft"
    await composer.synchronize()
    XCTAssertNil(composer.error)
    composer.close()
    let reopened = server.composer(storage: storage)
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Local offline draft")
    server.state.value.withLock { $0.networkError = nil }
    await reopened.synchronize()
    XCTAssertEqual(
      server.state.value.withLock { $0.remote.draftUserMessage?.text }, "Local offline draft")
    reopened.text = "New local work"
    server.state.value.withLock { $0.remote = textDraft("Other device") }
    await reopened.synchronize()
    XCTAssertNotNil(reopened.conflictingRemote)
    XCTAssertEqual(reopened.text, "New local work")
    XCTAssertEqual(server.state.value.withLock { $0.remote.draftUserMessage?.text }, "Other device")
    reopened.useRemote()
    XCTAssertEqual(reopened.text, "Other device")
  }

  func testOfflineClearSurvivesRestartAndCannotResurrectTheSentDraft() async throws {
    let server = DraftServer(remote: textDraft("Send me"))
    let storage = server.storage()
    let composer = server.composer(storage: storage)
    await composer.synchronize()
    server.state.value.withLock { $0.networkError = .notConnectedToInternet }
    composer.clear()
    await composer.synchronize()
    composer.close()
    let reopened = server.composer(storage: storage)
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "")
    server.state.value.withLock { $0.networkError = nil }
    await reopened.synchronize()
    XCTAssertEqual(server.state.value.withLock { $0.remote }, ComposerDraft())
  }

  func testCloudRejectionsRetainInputAndRecoverOnExplicitRetry() async {
    for status in [403, 500] {
      let server = DraftServer()
      let composer = server.composer()
      defer { composer.close() }
      composer.text = "Retain the rejected draft"
      server.state.value.withLock {
        $0.rejection = ChatHTTPResponse(
          status: status, body: "{\"error\":{\"message\":\"Draft rejected\"}}")
      }
      await composer.synchronize()
      XCTAssertTrue(composer.syncWarning?.contains("has not synced") == true)
      XCTAssertEqual(composer.text, "Retain the rejected draft")
      server.state.value.withLock { $0.rejection = nil }
      await composer.synchronize()
      XCTAssertNil(composer.syncWarning)
      XCTAssertEqual(
        server.state.value.withLock { $0.remote.draftUserMessage?.text },
        "Retain the rejected draft")
    }
  }

  func testBackgroundCancellationPreservesEditsAndResumesWithoutTheOldResponse() async throws {
    let gate = HTTPResponseGate()
    let started = expectation(description: "Draft hydration started before backgrounding")
    let count = DraftReadCount()
    let server = DraftServer(onRead: {
      let index = count.value.withLock {
        $0 += 1
        return $0
      }
      if index == 1 {
        started.fulfill()
        await gate.wait()
      }
    })
    let storage = server.storage()
    let composer = server.composer(storage: storage)
    defer {
      composer.close()
      gate.open()
    }
    let opening = Task { await composer.synchronize() }
    await fulfillment(of: [started], timeout: 2)
    composer.setScenePhase(.background)
    composer.text = "Edit retained while synchronization is paused"
    await composer.synchronize()
    XCTAssertEqual(server.state.value.withLock { $0.remote }, ComposerDraft())

    composer.setScenePhase(.active)
    await composer.synchronize()
    gate.open()
    await opening.value
    XCTAssertNil(composer.error)
    XCTAssertEqual(
      server.state.value.withLock { $0.remote.draftUserMessage?.text },
      "Edit retained while synchronization is paused")
    composer.close()
    let reopened = server.composer(storage: storage)
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Edit retained while synchronization is paused")
  }
}

@MainActor
final class ComposerRichDraftTests: XCTestCase {
  func testRetiredEditorCannotOverwriteTheReplacementDraftAfterClearAndRestart() async throws {
    let server = DraftServer()
    let storage = server.storage()
    let composer = server.composer(storage: storage)
    defer { composer.close() }
    composer.text = "Original draft"
    let retired = try XCTUnwrap(composer.editorBlocks.first)
    composer.clear()
    composer.editBlock(retired.id, text: "Late native callback")
    XCTAssertTrue(composer.text.isEmpty)
    let current = try XCTUnwrap(composer.editorBlocks.first)
    composer.editBlock(current.id, text: "Replacement draft")
    await composer.synchronize()
    let saved = try await ChatDraftRepository(client: server.http.client).load(
      .workspace)
    XCTAssertEqual(saved.draftUserMessage?.text, "Replacement draft")
    composer.close()
    let reopened = server.composer(storage: storage)
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Replacement draft")
  }

  func testRichQuoteAndAttachmentsRoundTripRestartAndRemoteConflictChoice() async throws {
    let remote = try quotedRichDraft()
    let server = DraftServer(remote: remote)
    let storage = server.storage()
    let composer = server.composer(storage: storage)
    defer { composer.close() }
    await composer.synchronize()
    try await waitForBusinessResult(watching: composer) { composer.attachments.isReady }
    composer.text = "Review 🌷 new this "
    let note = try XCTUnwrap(composer.editorBlocks.first(where: \.isFeedback))
    var content = note.content
    content.parts.append(contentsOf: [
      .object(["type": .string("text"), "text": .string(" More context")]),
      .object([
        "type": .string("chat_thread"), "threadId": .string(MentionNavigationFixture.thread(30)),
        "titleSnapshot": .string("Project 30")
      ])
    ])
    composer.editBlock(note.id, document: content)
    await composer.synchronize()
    let saved = composer.value
    XCTAssertEqual(server.state.value.withLock { $0.remote }, saved)
    XCTAssertEqual(saved.draftAttachments, remote.draftAttachments)
    XCTAssertEqual(saved.draftUserMessage?.parts.first, remote.draftUserMessage?.parts.first)
    XCTAssertEqual(
      saved.draftUserMessage?.parts.last?["source"], remote.draftUserMessage?.parts.last?["source"])
    XCTAssertEqual(
      saved.draftUserMessage?.parts.last?["range"], remote.draftUserMessage?.parts.last?["range"])
    composer.close()

    let reopened = server.composer(storage: storage)
    defer { reopened.close() }
    XCTAssertEqual(reopened.value, saved)
    let restored = try XCTUnwrap(reopened.editorBlocks.first(where: \.isFeedback))
    XCTAssertEqual(restored.content, content)
    reopened.editBlock(restored.id, text: "Local change")
    server.state.value.withLock { $0.remote = remote }
    await reopened.synchronize()
    XCTAssertNotNil(reopened.conflictingRemote)
    reopened.useRemote()
    XCTAssertEqual(reopened.value, remote)
  }

  func testRichDraftConflictKeepsLocalTextReferencesAndAttachments() async throws {
    let remote = try richDraft()
    let server = DraftServer(remote: remote)
    let storage = server.storage()
    let composer = server.composer(storage: storage)
    defer { composer.close() }
    await composer.synchronize()
    try await waitForBusinessResult(watching: composer) { composer.attachments.isReady }
    composer.text += "\nCompare the alternatives"
    let local = composer.value
    server.state.value.withLock { $0.remote = textDraft("Edited on another device") }
    await composer.synchronize()
    XCTAssertNotNil(composer.conflictingRemote)
    XCTAssertEqual(composer.value, local)
    composer.keepLocal()
    await composer.synchronize()
    XCTAssertNil(composer.conflictingRemote)
    XCTAssertEqual(server.state.value.withLock { $0.remote }, local)
    XCTAssertEqual(local.draftAttachments, remote.draftAttachments)
    XCTAssertEqual(
      local.draftUserMessage?.parts.filter { $0["type"]?.string != "text" },
      remote.draftUserMessage?.parts.filter { $0["type"]?.string != "text" })
    composer.close()
    let reopened = server.composer(storage: storage)
    defer { reopened.close() }
    XCTAssertEqual(reopened.value, local)
  }
}

private func textDraft(_ text: String) -> ComposerDraft {
  var document = ChatDraftDocument()
  document.replaceText(text)
  return ComposerDraft(document: document)
}

private func quotedRichDraft() throws -> ComposerDraft {
  let rich = try richDraft()
  let quote = try JSONDecoder().decode(
    MessageJSON.self,
    from: Data(
      #"{"type":"feedback","quote":"PWA passage","eventId":"pwa-event","range":{"start":3,"end":14},"source":{"type":"mail","id":"mail","status":"sent","sentId":"sent"},"note":[{"type":"text","text":"Compare "},{"type":"chat_thread","threadId":"74000000-0000-4000-8000-000000000001","titleSnapshot":"Planner"},{"type":"text","text":"now"}]}"#
        .utf8))
  return ComposerDraft(
    document: ChatDraftDocument(
      parts: [
        .object(["type": .string("additional_info"), "text": .string("Keep the source context")])
      ] + (rich.draftUserMessage?.parts ?? []) + [quote]),
    attachments: rich.draftAttachments)
}

private func richDraft() throws -> ComposerDraft {
  try JSONDecoder().decode(
    ComposerDraft.self,
    from: Data(
      #"{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Review this "},{"type":"chat_thread","threadId":"43000000-0000-4000-8000-000000000001","titleSnapshot":"Plan"},{"type":"file","fileId":"file","filenameSnapshot":"notes.txt","contentType":"text/plain","annotatedFileId":"annotated","annotations":{"marks":[]}}]},"draftAttachments":[{"id":"file","url":"artifact://file","filename":"notes.txt","contentType":"text/plain","size":5}]}"#
        .utf8))
}

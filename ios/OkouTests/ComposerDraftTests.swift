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
  func testRealtimeUpdateKeepsEditorWithoutConflict() async throws {
    let signature = String(repeating: "a", count: 64)
    let snapshot = try JSONDecoder().decode(
      DraftSnapshot.self,
      from: Data(#"{"epoch":0,"revision":1,"ydoc":"AAA=","signature":"\#(signature)"}"#.utf8))
    var initial = textDraft("Start")
    initial.sync = snapshot
    let server = DraftServer(remote: initial)
    let composer = server.composer()
    defer { composer.close() }
    await composer.synchronize()
    let generation = composer.editorGeneration
    var changed = textDraft("From the other device")
    changed.sync = snapshot
    server.remote = changed
    await composer.synchronize()
    XCTAssertEqual(composer.text, "From the other device")
    XCTAssertEqual(composer.editorGeneration, generation)
    XCTAssertNil(composer.conflictingRemote)
    XCTAssertEqual(server.state.value.withLock { $0.writes }, 0)
  }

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
    let reopened = server.storage()
    XCTAssertEqual(try reopened.load(key, as: String.self), "unreadable draft record")
    let next = server.composer(storage: reopened)
    defer { next.close() }
    XCTAssertNotNil(next.error)
    XCTAssertFalse(next.canSend)
    XCTAssertTrue(server.state.value.withLock { $0.paths.isEmpty })
  }

  func testRemoteMetadataCannotOwnOrRemoveADeviceFile() async throws {
    let server = DraftServer()
    let source = server.directory.appendingPathComponent("provider-file.txt")
    try Data("Keep provider-owned bytes".utf8).write(to: source)
    var remote = try richDraft()
    let file = try XCTUnwrap(remote.draftAttachments?.first?.attachment)
    remote.draftAttachments = [.init(attachment: file, url: source.absoluteString)]
    server.remote = remote
    let composer = server.composer()
    defer { composer.close() }
    await composer.synchronize()
    XCTAssertFalse(composer.canSend)
    XCTAssertNotNil(composer.attachments.error)
    composer.clear()
    composer.close()
    XCTAssertEqual(try Data(contentsOf: source), Data("Keep provider-owned bytes".utf8))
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
    let saved = try await server.readBack()
    XCTAssertEqual(
      saved.draftUserMessage?.parts.filter { $0["type"]?.string != "text" },
      try richDraft().draftUserMessage?.parts.filter { $0["type"]?.string != "text" })
    first.close()
    let reopened = server.composer(storage: server.storage())
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Review this carefully")
    try await waitForBusinessResult(watching: reopened) { reopened.attachments.isReady }
    XCTAssertEqual(reopened.attachments.uploaded.first?.id, "file")
    XCTAssertEqual(reopened.value, saved)
    XCTAssertTrue(server.state.value.withLock { $0.paths.allSatisfy { !$0.contains("POST") } })
  }

  func testLatestEditWinsAcrossDelayedReadsAndWrites() async throws {
    for race in EditRace.allCases { try await reconcileEdit(race) }
  }

  private enum EditRace: CaseIterable { case initialRead, clearDuringRead, previousWrite }

  private func reconcileEdit(_ race: EditRace) async throws {
    let pending = DraftRequest(expectation(description: "Pending draft request"))
    let server = DraftServer(
      remote: textDraft("Other device"),
      onRead: { if race != .previousWrite { await pending.intercept() } },
      onWrite: { _ in if race == .previousWrite { await pending.intercept() } })
    let composer = server.composer()
    defer { composer.close() }
    if race == .previousWrite {
      await composer.synchronize()
      composer.text = "First save"
    }

    let syncing = Task { await composer.synchronize() }
    defer {
      pending.release()
      syncing.cancel()
      await syncing.value
    }
    await fulfillment(of: [pending.sent], timeout: 2)
    composer.text = "New input"
    if race != .initialRead { composer.clear() }
    if race == .previousWrite { composer.text = "Final input" }
    let expected = composer.text
    XCTAssertEqual(
      expected, race == .initialRead ? "New input" : race == .previousWrite ? "Final input" : "")
    pending.release()
    await syncing.value
    XCTAssertEqual(composer.text, expected)
    let saved = try await server.readBack()
    XCTAssertEqual(saved.draftUserMessage?.text ?? "", expected)
    if race == .previousWrite {
      composer.clear()
      await composer.synchronize()
      let empty = try await server.readBack()
      XCTAssertEqual(empty, ComposerDraft())
    }
  }

  func testOfflineEditsAndClearsPersistUntilConfirmedAfterRestart() async throws {
    for clearing in [true, false] {
      let initial = clearing ? textDraft("Already sent") : ComposerDraft()
      let server = DraftServer(remote: initial)
      let first = server.composer(storage: server.storage())
      await first.synchronize()
      server.setOffline(true)
      if clearing { first.clear() } else { first.text = "Local edit" }
      await first.synchronize()
      XCTAssertNil(first.error)
      first.close()
      XCTAssertEqual(server.remote, initial)

      let recovered = server.composer(storage: server.storage())
      defer { recovered.close() }
      XCTAssertEqual(recovered.text, clearing ? "" : "Local edit")
      server.setOffline(false)
      await recovered.synchronize()
      let saved = try await server.readBack()
      if clearing {
        XCTAssertEqual(saved, ComposerDraft())
      } else {
        XCTAssertEqual(saved.draftUserMessage?.text, "Local edit")
        recovered.text = "New local work"
        server.remote = textDraft("Other device")
        await recovered.synchronize()
        XCTAssertNotNil(recovered.conflictingRemote)
        XCTAssertEqual(recovered.text, "New local work")
        XCTAssertEqual(server.remote.draftUserMessage?.text, "Other device")
        recovered.useRemote()
        XCTAssertEqual(recovered.text, "Other device")
      }
    }
  }

  func testCloudRejectionsRetainInputAndRecoverOnExplicitRetry() async {
    for status in [403, 500] {
      let server = DraftServer()
      let composer = server.composer()
      defer { composer.close() }
      composer.text = "Retain the rejected draft"
      server.state.value.withLock {
        $0.rejection = ChatHTTPResponse(
          status: status, errorCode: status == 403 ? "FORBIDDEN" : "INTERNAL_SERVER_ERROR",
          message: "Draft rejected")
      }
      await composer.synchronize()
      XCTAssertTrue(composer.syncWarning?.contains("has not synced") == true)
      XCTAssertEqual(composer.text, "Retain the rejected draft")
      server.state.value.withLock { $0.rejection = nil }
      await composer.synchronize()
      XCTAssertNil(composer.syncWarning)
      XCTAssertEqual(
        server.remote.draftUserMessage?.text,
        "Retain the rejected draft")
    }
  }

  func testBackgroundCancellationPreservesEditsAndResumesWithoutTheOldResponse() async throws {
    let pending = DraftRequest(expectation(description: "Draft hydration"))
    let server = DraftServer(onRead: { await pending.intercept() })
    let storage = server.storage()
    let composer = server.composer(storage: storage)
    defer { composer.close() }
    let opening = Task { await composer.synchronize() }
    defer {
      pending.release()
      opening.cancel()
      await opening.value
    }
    await fulfillment(of: [pending.sent], timeout: 2)
    composer.setScenePhase(.background)
    composer.text = "Edit retained while synchronization is paused"
    await composer.synchronize()
    XCTAssertEqual(server.remote, ComposerDraft())

    composer.setScenePhase(.active)
    await composer.synchronize()
    pending.release()
    await opening.value
    XCTAssertNil(composer.error)
    XCTAssertEqual(
      server.remote.draftUserMessage?.text,
      "Edit retained while synchronization is paused")
    composer.close()
    let reopened = server.composer(storage: server.storage())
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
    let saved = try await server.readBack()
    XCTAssertEqual(saved.draftUserMessage?.text, "Replacement draft")
    composer.close()
    let reopened = server.composer(storage: server.storage())
    defer { reopened.close() }
    XCTAssertEqual(reopened.text, "Replacement draft")
  }

  func testVisibleComposerRestoresAndEditsAnArtifactInARemoteQuote() async throws {
    let artifact = MessageJSON.object([
      "type": .string("artifact"), "artifactId": .string("40000000-0000-4000-8000-000000000072"),
      "titleSnapshot": .string("Plan.pdf")
    ])
    let quote = MessageJSON.object([
      "type": .string("feedback"), "quote": .string("Which plan?"), "note": .array([artifact])
    ])
    let server = DraftServer(remote: ComposerDraft(document: ChatDraftDocument(parts: [quote])))
    let composer = server.composer()
    defer { composer.close() }
    var visibleNote: ChatDraftDocument?
    let subscription = try composer.store.watch(composer.presentation) {
      visibleNote = composer.editorBlocks.first(where: \.isFeedback)?.content
    }
    defer { try! subscription.cancel() }

    await composer.synchronize()
    XCTAssertEqual(visibleNote?.parts, [artifact])
    let note = try XCTUnwrap(composer.editorBlocks.first(where: \.isFeedback))
    let reply = MessageJSON.object(["type": .string("text"), "text": .string(" please")])
    composer.editBlock(note.id, document: ChatDraftDocument(parts: [artifact, reply]))
    await composer.synchronize()
    let saved = try await server.readBack()
    XCTAssertEqual(saved.draftUserMessage?.parts.first?["note"], .array([artifact, reply]))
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
    let confirmed = try await server.readBack()
    XCTAssertEqual(confirmed, saved)
    XCTAssertEqual(saved.draftAttachments, remote.draftAttachments)
    XCTAssertEqual(saved.draftUserMessage?.parts.first, remote.draftUserMessage?.parts.first)
    XCTAssertEqual(
      saved.draftUserMessage?.parts.last?["source"], remote.draftUserMessage?.parts.last?["source"])
    XCTAssertEqual(
      saved.draftUserMessage?.parts.last?["range"], remote.draftUserMessage?.parts.last?["range"])
    composer.close()

    let reopened = server.composer(storage: server.storage())
    defer { reopened.close() }
    XCTAssertEqual(reopened.value, saved)
    let restored = try XCTUnwrap(reopened.editorBlocks.first(where: \.isFeedback))
    XCTAssertEqual(restored.content, content)
    reopened.editBlock(restored.id, text: "Local change")
    server.remote = remote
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
    server.remote = textDraft("Edited on another device")
    await composer.synchronize()
    XCTAssertNotNil(composer.conflictingRemote)
    XCTAssertEqual(composer.value, local)
    composer.keepLocal()
    await composer.synchronize()
    XCTAssertNil(composer.conflictingRemote)
    let confirmed = try await server.readBack()
    XCTAssertEqual(confirmed, local)
    XCTAssertEqual(local.draftAttachments, remote.draftAttachments)
    XCTAssertEqual(
      local.draftUserMessage?.parts.filter { $0["type"]?.string != "text" },
      remote.draftUserMessage?.parts.filter { $0["type"]?.string != "text" })
    composer.close()
    let reopened = server.composer(storage: server.storage())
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

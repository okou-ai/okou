import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import UIKit
import XCTest

@testable import Okou

@MainActor
final class DraftDecisionTests: XCTestCase {
  private func note(_ text: String) -> ComposerDraft {
    var doc = ChatDraftDocument()
    doc.replaceText(text)
    return ComposerDraft(document: doc)
  }

  func testFailedReadDoesNotClaimAnEditOrAllowReplacingAnUnseenDraft() async throws {
    let server = DraftServer(remote: note("from another device"))
    server.setOffline(true)
    let editor = server.composer()
    defer { editor.close() }
    do {
      try await editor.prependSuggestion(note("suggestion"))
      XCTFail("A suggestion needs a confirmed draft")
    } catch ChatError.composerUnavailable {
      XCTAssertTrue(editor.text.isEmpty)
    }
    XCTAssertNil(editor.syncWarning)
    server.setOffline(false)
    await editor.synchronize()
    XCTAssertEqual(editor.text, "from another device")
  }

  func testDismissingAnOfflineEditKeepsSyncingAndWarnsAgainAfterRecovery() async throws {
    let server = DraftServer()
    let editor = server.composer(storage: server.storage())
    defer { editor.close() }
    server.setOffline(true)
    editor.text = "first edit"
    await editor.synchronize()
    XCTAssertNotNil(editor.syncWarning)
    editor.attachments.error = "Import failed"
    XCTAssertEqual(
      editor.currentPresentation.notice(deliveryError: nil), .attachment("Import failed"))
    XCTAssertEqual(
      editor.currentPresentation.notice(deliveryError: "Send failed"), .delivery("Send failed"))
    editor.dismissWriteNotice()
    XCTAssertNil(editor.currentPresentation.notice(deliveryError: nil))
    editor.text = "latest edit"
    editor.setScenePhase(.background)
    editor.setScenePhase(.active)
    await editor.synchronize()
    XCTAssertNil(editor.syncWarning)
    XCTAssertEqual(editor.text, "latest edit")
    server.setOffline(false)
    await editor.synchronize()
    let confirmed = try await server.readBack()
    XCTAssertEqual(confirmed.draftUserMessage?.text, "latest edit")
    server.setOffline(true)
    editor.text = ""
    await editor.synchronize()
    XCTAssertNotNil(editor.syncWarning, "An intentional clear still needs to sync")
  }

  func testSuccessfulPreflightDoesNotRearmADismissedWriteFailure() async throws {
    let server = DraftServer(
      remote: try liveDraft("base", revision: 1),
      onCommit: { _, _ in throw URLError(.secureConnectionFailed) })
    let editor = server.composer()
    defer { editor.close() }
    await editor.synchronize()
    editor.text = "local"
    await editor.synchronize()
    XCTAssertNotNil(editor.syncWarning)
    editor.dismissSyncWarning()
    await editor.synchronize()
    XCTAssertNil(editor.syncWarning)
    XCTAssertEqual(editor.text, "local")
  }

  func testReopeningAfterOfflineEditingCanRecoverAndPublishTheExactText() async throws {
    let server = DraftServer()
    server.setOffline(true)
    let phone = server.composer(storage: server.storage())
    let intro = String(repeating: "北区 ✈️ café\n", count: 512)
    let before = ChatDraftDocument(parts: [
      .object([
        "type": .string("text"), "text": .string(intro + "end"), "language": .string("mixed")
      ])
    ])
    let unchanged = ComposerAttributedDocument.document(
      NSAttributedString(string: (intro + "end").decomposedStringWithCanonicalMapping),
      preserving: before)
    XCTAssertEqual(unchanged.parts.first?["language"], .string("mixed"))
    let revised = intro + "Tuesday 🏕️\nend"
    let text = ComposerAttributedDocument.document(
      NSAttributedString(string: revised), preserving: unchanged)
    XCTAssertEqual(text.text, revised)
    phone.text = text.text
    await phone.synchronize()
    XCTAssertNotNil(phone.syncWarning)
    phone.close()
    server.setOffline(false)
    let next = server.composer(storage: server.storage())
    defer { next.close() }
    XCTAssertEqual(next.text, revised)
    await next.synchronize()
    let confirmed = try await server.readBack()
    XCTAssertEqual(confirmed.draftUserMessage?.text, next.text)
    XCTAssertNil(next.syncWarning)
    let empty = ComposerAttributedDocument.document(
      NSAttributedString(string: ""), preserving: next.document)
    XCTAssertTrue(empty.parts.isEmpty)
  }

  private func planReference(_ index: Int) -> MessageJSON {
    ComposerMentionSuggestion(
      referenceID: MentionNavigationFixture.thread(index), title: "Plan", kind: .chat
    ).part
  }

  func testEditingLongTextBetweenChatReferencesKeepsBothTargetsInOrder() {
    let first = planReference(1)
    let second = planReference(2)
    let note = String(repeating: "北区 👨‍👧 café\n", count: 1_600)
    let original = ChatDraftDocument(parts: [
      first, .object(["type": .string("text"), "text": .string(note)]), second
    ])
    let input = NSMutableAttributedString(
      attributedString: ComposerAttributedDocument.attributed(original))
    input.insert(NSAttributedString(string: "明天 👍🏽"), at: input.length - 1)
    let edited = ComposerAttributedDocument.document(input, preserving: original)
    XCTAssertEqual(
      edited.parts,
      [first, .object(["type": .string("text"), "text": .string(note + "明天 👍🏽")]), second])
  }

  func testEquivalentTextKeepsMetadataButReplacingOnlyTheChatChangesItsTarget() {
    let chat = planReference(1)
    let original = ChatDraftDocument(parts: [
      .object(["type": .string("text"), "text": .string("café"), "language": .string("fr")]),
      chat
    ])
    let input = NSMutableAttributedString(string: "café".decomposedStringWithCanonicalMapping)
    input.append(ComposerAttributedDocument.attributed(.init(parts: [chat])))
    let unchanged = ComposerAttributedDocument.document(input, preserving: original)
    XCTAssertEqual(unchanged, original)

    let replacement = planReference(2)
    input.replaceCharacters(
      in: NSRange(location: input.length - 1, length: 1),
      with: ComposerAttributedDocument.attributed(.init(parts: [replacement])))
    let edited = ComposerAttributedDocument.document(input, preserving: unchanged)
    XCTAssertEqual(edited.text, original.text)
    XCTAssertEqual(
      edited.parts.compactMap { $0["threadId"]?.string }, [MentionNavigationFixture.thread(2)])
  }

  func testUndoRestoresFileAndSourcePositionsAroundAChatReference() {
    let chat = planReference(1)
    let file = MessageJSON.object(["type": .string("file"), "fileId": .string(storeEventID(4))])
    let source = MessageJSON.object(["type": .string("additional_info"), "text": .string("Notes")])
    let original = ChatDraftDocument(parts: [
      source, chat, file, .object(["type": .string("text"), "text": .string("Résumé")])
    ])
    let snapshot = ComposerAttributedDocument.attributed(original)
    let cut = ComposerAttributedDocument.document(
      NSAttributedString(string: ""), preserving: original)
    XCTAssertEqual(cut.parts, [source, file])
    XCTAssertEqual(ComposerAttributedDocument.document(snapshot, preserving: cut), original)
  }

  func testInlineReferenceAttachmentStaysWithinTheSurroundingLineHeight() {
    let font = ComposerAttributedDocument.font
    let attachment = ComposerReferenceAttachment(part: planReference(1), font: font)
    let bounds = attachment.attachmentBounds(
      for: nil, proposedLineFragment: CGRect(x: 0, y: 0, width: 320, height: font.lineHeight),
      glyphPosition: .zero, characterIndex: 0)
    XCTAssertEqual(bounds.height, ceil(font.lineHeight))
    XCTAssertEqual(bounds.minY, font.descender)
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

  func testReconnectPublishesADismissedEditWithoutAnInitialServerVersion() async throws {
    let server = DraftServer()
    let editor = server.composer(storage: server.storage())
    defer { editor.close() }
    server.setOffline(true)
    editor.text = "written offline"
    await editor.synchronize()
    XCTAssertNotNil(editor.syncWarning)
    editor.dismissWriteNotice()
    editor.loadIfNeeded()
    XCTAssertEqual(server.state.value.withLock { $0.paths }, ["GET /api/chat-drafts/composer"])

    server.setOffline(false)
    editor.recoverDraftSubscription()
    try await waitForBusinessResult(watching: editor) {
      !editor.currentPresentation.status.hasPendingSyncIssue
    }
    XCTAssertEqual(server.remote.draftUserMessage?.text, "written offline")
    XCTAssertEqual(server.state.value.withLock { $0.writes }, 1)
    XCTAssertEqual(
      server.state.value.withLock { $0.paths },
      [
        "GET /api/chat-drafts/composer", "GET /api/chat-drafts/composer",
        "PATCH /api/chat-drafts/composer"
      ])
  }

  func testRecoveringBeforeTheFirstLiveReadProtectsBothIndependentDrafts() async throws {
    let server = DraftServer(remote: try liveDraft("other device", revision: 2))
    let editor = server.composer(storage: server.storage())
    defer { editor.close() }
    server.setOffline(true)
    editor.text = "written offline"
    await editor.synchronize()
    editor.dismissWriteNotice()
    server.setOffline(false)
    editor.recoverDraftSubscription()
    try await waitForBusinessResult(watching: editor) { editor.conflictingRemote != nil }
    XCTAssertEqual(editor.text, "written offline")
    XCTAssertEqual(editor.conflictingRemote?.draftUserMessage?.text, "other device")
    XCTAssertFalse(editor.canSend)
    XCTAssertEqual(
      server.state.value.withLock { $0.paths },
      [
        "GET /api/chat-drafts/composer", "GET /api/chat-drafts/composer"
      ])
    editor.useRemote()
    XCTAssertEqual(editor.text, "other device")
    XCTAssertTrue(editor.canSend)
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
    let context = MessageJSON.object([
      "type": .string("additional_info"), "text": .string("From suggestions")
    ])
    let typed = ComposerAttributedDocument.document(
      NSAttributedString(string: "prepare a summary"), preserving: .init(parts: [context]))
    XCTAssertEqual(typed.parts.first, context)
    let input = NSMutableAttributedString(
      attributedString: ComposerAttributedDocument.attributed(typed))
    let project = MessageJSON.object([
      "type": .string("project"), "projectId": .string(storeThreadID),
      "nameSnapshot": .string("Forecast")
    ])
    input.append(ComposerAttributedDocument.attributed(.init(parts: [project])))
    let suggestion = ComposerAttributedDocument.document(input, preserving: typed)
    XCTAssertTrue(suggestion.parts.contains(project))
    try await editor.prependSuggestion(ComposerDraft(document: suggestion))
    XCTAssertEqual(editor.text, "prepare a summary\n\nuse the blue version")
    await editor.synchronize()
    XCTAssertEqual(server.remote.draftUserMessage?.text, editor.text)
    let saved = try await server.readBack()
    XCTAssertEqual(saved.draftUserMessage?.parts.first, context)
    XCTAssertTrue(try XCTUnwrap(saved.draftUserMessage).parts.contains(project))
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
    XCTAssertEqual(server.remote.draftUserMessage?.text, editor.text)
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

extension DraftDecisionTests {
  private func liveAttachmentDraft(
    _ text: String, files: [ChatAttachment], revision: Int, marker: String
  ) throws -> ComposerDraft {
    var parts: [MessageJSON] = []
    if !text.isEmpty {
      parts.append(.object(["type": .string("text"), "text": .string(text)]))
    }
    parts.append(contentsOf: files.map(ComposerDraft.filePart))
    var draft = ComposerDraft(
      document: ChatDraftDocument(parts: parts),
      attachments: try files.map {
        ComposerDraft.DraftAttachment(attachment: $0, url: try XCTUnwrap($0.url))
      })
    let signature = String(repeating: marker, count: 64)
    draft.sync = try JSONDecoder().decode(
      DraftSnapshot.self,
      from: Data(
        #"{"epoch":0,"revision":\#(revision),"ydoc":"AAA=","signature":"\#(signature)"}"#.utf8
      ))
    return draft
  }

  func testLiveRemoteTextUpdateWithAttachmentKeepsEditorAndReadyAttachment() async throws {
    let photo = ChatAttachment(
      id: storeEventID(10), filename: "photo.jpg", contentType: "image/jpeg", size: 4_100_000,
      url: "https://cdn.example.com/photo.jpg")
    let notes = ChatAttachment(
      id: storeEventID(11), filename: "notes.txt", contentType: "text/plain", size: 128,
      url: "https://cdn.example.com/notes.txt")
    let server = DraftServer(
      remote: try liveAttachmentDraft("v1", files: [photo], revision: 1, marker: "a"))
    let editor = server.composer()
    defer { editor.close() }
    await editor.synchronize()
    try await waitForBusinessResult(watching: editor) { editor.attachments.isReady }
    let initialGeneration = editor.editorGeneration
    let initialBlockIDs = editor.editorBlocks.map(\.id)
    let initialInputID = editor.attachments.inputID
    let initialAttachmentIDs = editor.attachments.items.map(\.id)
    XCTAssertEqual(initialAttachmentIDs.count, 1)
    XCTAssertTrue(editor.canSend)
    XCTAssertEqual(
      server.state.value.withLock { $0.paths.filter { $0 == "GET /api/web/file-url" }.count }, 1)

    let v2 = try liveAttachmentDraft("v2 from web", files: [photo], revision: 2, marker: "b")
    server.remote = v2
    editor.remoteDraftChanged(
      DraftVersion(epoch: 0, revision: 2, signature: try XCTUnwrap(v2.sync?.signature)))
    try await waitForBusinessResult(watching: editor) { editor.text == "v2 from web" }
    XCTAssertEqual(editor.editorGeneration, initialGeneration)
    XCTAssertEqual(editor.editorBlocks.map(\.id), initialBlockIDs)
    XCTAssertEqual(editor.attachments.inputID, initialInputID)
    XCTAssertEqual(editor.attachments.items.map(\.id), initialAttachmentIDs)
    XCTAssertTrue(editor.attachments.isReady)
    XCTAssertTrue(editor.canSend)
    XCTAssertEqual(
      server.state.value.withLock { $0.paths.filter { $0 == "GET /api/web/file-url" }.count }, 1)

    let v3 = try liveAttachmentDraft(
      "v3 with notes", files: [photo, notes], revision: 3, marker: "c")
    server.remote = v3
    editor.remoteDraftChanged(
      DraftVersion(epoch: 0, revision: 3, signature: try XCTUnwrap(v3.sync?.signature)))
    try await waitForBusinessResult(watching: editor) {
      editor.text == "v3 with notes" && editor.attachments.items.count == 2
        && editor.attachments.isReady
    }
    XCTAssertEqual(editor.editorGeneration, initialGeneration)
    XCTAssertEqual(editor.attachments.inputID, initialInputID)
    XCTAssertEqual(editor.attachments.items.first?.id, initialAttachmentIDs.first)
    XCTAssertEqual(
      server.state.value.withLock { $0.paths.filter { $0 == "GET /api/web/file-url" }.count }, 2)
  }

  func testLiveRemoteEditWithFeedbackQuotePreservesEditorsUntilQuotesChange() async throws {
    func feedbackDraft(
      _ parts: [MessageJSON], revision: Int, marker: String
    ) throws -> ComposerDraft {
      var draft = ComposerDraft(document: ChatDraftDocument(parts: parts))
      let signature = String(repeating: marker, count: 64)
      draft.sync = try JSONDecoder().decode(
        DraftSnapshot.self,
        from: Data(
          #"{"epoch":0,"revision":\#(revision),"ydoc":"AAA=","signature":"\#(signature)"}"#.utf8
        ))
      return draft
    }
    func quote(_ text: String, note: String) -> MessageJSON {
      .object([
        "type": .string("feedback"), "quote": .string(text),
        "note": .array([.object(["type": .string("text"), "text": .string(note)])])
      ])
    }
    let server = DraftServer(
      remote: try feedbackDraft([quote("First quote", note: "n1")], revision: 1, marker: "a"))
    let editor = server.composer()
    defer { editor.close() }
    await editor.synchronize()
    let initialGeneration = editor.editorGeneration
    let initialBlockIDs = editor.editorBlocks.map(\.id)
    XCTAssertEqual(initialBlockIDs.count, 3)

    let v2 = try feedbackDraft([quote("First quote", note: "n2")], revision: 2, marker: "b")
    server.remote = v2
    editor.remoteDraftChanged(
      DraftVersion(epoch: 0, revision: 2, signature: try XCTUnwrap(v2.sync?.signature)))
    try await waitForBusinessResult(watching: editor) {
      editor.editorBlocks.count == 3 && editor.editorBlocks[1].content.text == "n2"
    }
    XCTAssertEqual(editor.editorGeneration, initialGeneration)
    XCTAssertEqual(editor.editorBlocks.map(\.id), initialBlockIDs)

    let v3 = try feedbackDraft(
      [quote("First quote", note: "n2"), quote("Second quote", note: "n3")],
      revision: 3, marker: "c")
    server.remote = v3
    editor.remoteDraftChanged(
      DraftVersion(epoch: 0, revision: 3, signature: try XCTUnwrap(v3.sync?.signature)))
    try await waitForBusinessResult(watching: editor) { editor.editorBlocks.count == 5 }
    XCTAssertNotEqual(editor.editorGeneration, initialGeneration)
  }
}

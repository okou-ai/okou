import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatComposerMentionTests: XCTestCase {
  func testCandidatesMatchWorkspaceScopeOrderingFilteringAndLimits() async throws {
    let navigation = MentionNavigationFixture()
    let workspace = try await navigation.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    let source = workspace.mentionTestSource
    let chats = source.suggestions(for: "")
    XCTAssertEqual(chats.count, 25)
    // Sidebar pinOrder puts the older pin first; mention ordering uses activity.
    XCTAssertEqual(chats.first?.referenceID, MentionNavigationFixture.thread(35))
    XCTAssertEqual(chats.dropFirst().first?.referenceID, MentionNavigationFixture.thread(34))
    let filtered = source.suggestions(for: "pLaN")
    XCTAssertEqual(
      filtered.map(\.referenceID),
      [MentionNavigationFixture.thread(31)])
    XCTAssertEqual(filtered.map(\.title), ["Archived plan"])

    // The current chat is a valid reference, as on the PWA.
    XCTAssertEqual(
      source.suggestions(for: "Current").map(\.referenceID), [AttachmentFlowFixture.threadID])
    XCTAssertTrue(source.suggestions(for: "missing").isEmpty)
  }

  func testMultipleInlineReferencesPreserveCursorTextAndNativeUndoAcrossEdits()
    async throws
  {
    let navigation = MentionNavigationFixture()
    let workspace = try await navigation.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    let host = UIHostingController(rootView: MentionComposerHarness(workspace: workspace))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    input.insertText("Before @pl after 🌷")
    input.selectedRange = NSRange(location: 10, length: 0)
    try await waitForVisibleMentionCandidate(input, in: host.view)
    let first = try XCTUnwrap(mentionTable(in: host.view)?.visibleCells.first)
    XCTAssertTrue(first.accessibilityActivate())
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts.contains { $0["type"]?.string == "chat_thread" }
    }
    XCTAssertEqual(input.selectedRange, NSRange(location: 9, length: 0))
    XCTAssertEqual(input.text, "Before \u{fffc} after 🌷")
    XCTAssertTrue(input.isFirstResponder)
    input.insertText("and @project")
    try await eventually {
      mentionTable(in: host.view)?.visibleCells.first?.accessibilityLabel == "Chat: Project 30"
    }
    input.insertText("\n")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts.filter { $0["type"]?.string == "chat_thread" }.count == 2
    }
    let expected = MentionNavigationFixture.inlineReferenceDraft
    XCTAssertEqual(workspace.newComposer.document, expected)
    let expectedNativeText = "Before \u{fffc} and \u{fffc} after 🌷"
    XCTAssertEqual(input.text, expectedNativeText)
    try await eventually { input.undoManager?.groupingLevel == 0 }

    input.selectedRange = NSRange(location: 7, length: 1)
    input.deleteBackward()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts.filter { $0["type"]?.string == "chat_thread" }.count == 1
    }
    try await eventually { input.undoManager?.groupingLevel == 0 }
    input.undoManager?.undo()
    try await waitForBusinessResult(
      watching: workspace.newComposer,
      message:
        "After deletion undo: \(workspace.newComposer.document); text: \(String(describing: input.text))"
    ) { workspace.newComposer.document == expected }
    input.undoManager?.redo()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts.filter { $0["type"]?.string == "chat_thread" }.count == 1
    }
    input.undoManager?.undo()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document == expected
    }
    try await eventually { input.undoManager?.groupingLevel == 0 }

    input.selectedRange = NSRange(location: 0, length: input.text.utf16.count)
    input.insertText("Replacement 中文")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts.count == 1 && workspace.newChatDraft == "Replacement 中文"
    }
    input.undoManager?.undo()
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document == expected
    }
  }

  func testNativeMarkedTextConfirmationDoesNotInsertAMentionAndKeyboardNavigatesChats()
    async throws
  {
    let navigation = MentionNavigationFixture()
    let workspace = try await navigation.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    let host = UIHostingController(rootView: MentionComposerHarness(workspace: workspace))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    let editor = workspace.newComposer.editor
    input.insertText("@")
    try await waitForBusinessResult { !editor.mentionSuggestions.isEmpty }
    // An empty query has no implicit choice: Return still edits the draft.
    input.insertText("\n")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newChatDraft == "@\n"
    }
    input.insertText("@")
    input.setMarkedText("研究", selectedRange: NSRange(location: 2, length: 0))
    try await eventually {
      input.markedTextRange != nil && input.keyCommands?.contains { $0.input == "\r" } != true
    }
    input.unmarkText()
    input.insertText("\n")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newChatDraft.contains("研究\n")
    }
    XCTAssertTrue(workspace.newComposer.document.parts.allSatisfy { $0["type"]?.string == "text" })

    // Unmarking queues composition settlement on the main queue. Order the next
    // independent edit behind it, since the draft can commit before keys are ready.
    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      DispatchQueue.main.async { continuation.resume() }
    }
    try Task.checkCancellation()
    input.insertText("@")
    let target = try XCTUnwrap(
      workspace.mentionTestSource.suggestions(for: "").first {
        $0.referenceID == MentionNavigationFixture.thread(35)
      })
    try await waitForBusinessResult { editor.mentionSuggestions.contains(target) }
    try mentionKey(UIKeyCommand.inputDownArrow, input: input, host: host.view)
    try mentionKey(UIKeyCommand.inputDownArrow, input: input, host: host.view)
    try mentionKey(UIKeyCommand.inputUpArrow, input: input, host: host.view)
    input.insertText("\n")
    try await waitForBusinessResult(watching: workspace.newComposer) {
      workspace.newComposer.document.parts.contains(target.part)
    }
    XCTAssertTrue(input.isFirstResponder)
    XCTAssertTrue(navigation.paths.value.withLock { $0.allSatisfy { !$0.contains("/search") } })
    input.insertText("@")
    try await waitForBusinessResult { editor.mentionSuggestions.contains(target) }
    try mentionKey(UIKeyCommand.inputEscape, input: input, host: host.view)
    XCTAssertFalse(editor.handleMentionKey("\r", in: input))
    XCTAssertTrue(input.isFirstResponder)
    input.insertText("missing")
    input.insertText("\n")
    XCTAssertTrue(workspace.newChatDraft.hasSuffix("missing\n"))
  }

  func testQuotedNotesMixReferencesAndAttachmentsWithoutChangingQuoteSource() async throws {
    let fixture = AttachmentFlowFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let navigation = MentionNavigationFixture()
    let workspace = try await navigation.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    let message = ChatMessage(
      id: "quoted-event", role: .assistant, text: "A passage to compare", createdAt: .now,
      isQueued: false, isError: false)
    let quote = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: NSRange(location: 0, length: message.text.utf16.count)))
    let block = try XCTUnwrap(conversation.composer.addFeedback(quote))
    let source = workspace.mentionTestSource
    let chat = try XCTUnwrap(source.suggestions(for: "plan").first)
    let note = ChatDraftDocument(parts: [
      .object(["type": .string("text"), "text": .string("Compare ")]),
      chat.part,
      .object(["type": .string("text"), "text": .string(" ")])
    ])
    conversation.composer.editBlock(block, document: note)
    let file = FileManager.default.temporaryDirectory.appendingPathComponent(
      UUID().uuidString + ".txt")
    defer { try? FileManager.default.removeItem(at: file) }
    try Data("Reference comparison".utf8).write(to: file)
    conversation.attachmentDraft.importFiles([file])
    try await waitForBusinessResult(watching: conversation.composer) {
      conversation.attachmentDraft.hasAttachments && conversation.attachmentDraft.isReady
    }
    let expected = conversation.composer.value.draftUserMessage
    XCTAssertEqual(expected?.parts.first?["eventId"]?.string, "quoted-event")
    XCTAssertEqual(expected?.parts.first?["quote"]?.string, quote.quote)
    guard case .array(let parts) = expected?.parts.first?["note"] else {
      return XCTFail("Missing note")
    }
    XCTAssertEqual(
      parts.map { $0["type"]?.string }, ["text", "chat_thread", "text"])
    XCTAssertEqual(parts[1]["threadId"]?.string, MentionNavigationFixture.thread(31))
    XCTAssertEqual(expected?.parts.last?["fileId"]?.string, AttachmentFlowFixture.fileID)
    await conversation.send()
    let send = try JSONDecoder().decode(
      MentionSend.self, from: XCTUnwrap(fixture.state.value.withLock { $0.messages.first }))
    XCTAssertEqual(send.userMessage, expected)
    XCTAssertTrue(send.hasTextContent)
  }

  func testFirstSendMovesAChatReferenceIntoTheCreatedConversationAndRetainsFailedDelivery()
    async throws
  {
    let fixture = AttachmentFlowFixture(failSend: true)
    let workspace = WorkspaceStore(client: fixture.http.client, webURL: fixture.http.baseURL)
    addTeardownBlock { @MainActor in await workspace.close().value }
    await workspace.prepareWorkspaceComposer()
    let navigation = MentionNavigationFixture()
    let candidates = try await navigation.workspace()
    addTeardownBlock { @MainActor in await candidates.close().value }
    let reference = try XCTUnwrap(
      candidates.mentionTestSource.suggestions(for: "plan").first)
    let draft = ChatDraftDocument(parts: [
      reference.part, .object(["type": .string("text"), "text": .string(" ")])
    ])
    let expected = ChatDraftDocument(parts: [reference.part])
    let block = try XCTUnwrap(workspace.newComposer.editorBlocks.first)
    workspace.newComposer.editBlock(block.id, document: draft)
    XCTAssertEqual(workspace.newComposer.document, draft)
    await workspace.sendNewChat()
    let conversation = try XCTUnwrap(workspace.selectedConversation)
    let pending = try XCTUnwrap(conversation.pending.first)
    XCTAssertEqual(pending.document, expected)
    XCTAssertTrue(pending.needsRetry)
    XCTAssertFalse(workspace.newComposer.hasContent)
    await conversation.retry(pending)
    let sends = try fixture.state.value.withLock { $0.messages }.map {
      try JSONDecoder().decode(MentionSend.self, from: $0)
    }
    XCTAssertEqual(sends.count, 2)
    XCTAssertEqual(sends[0].userMessage, expected)
    XCTAssertTrue(sends.allSatisfy(\.hasTextContent))
    XCTAssertEqual(
      sends[0].userMessage.parts.first?["threadId"]?.string, MentionNavigationFixture.thread(31))
    XCTAssertEqual(sends[0].clientEventId, sends[1].clientEventId)
  }

  private func mentionKey(
    _ key: String, input: ComposerTextView, host: UIView,
    file: StaticString = #filePath, line: UInt = #line
  ) throws {
    let command = try XCTUnwrap(
      input.keyCommands?.first { $0.input == key && $0.modifierFlags.isEmpty },
      "Missing mention key \(String(reflecting: key)); " + mentionState(input, in: host),
      file: file, line: line)
    XCTAssertTrue(
      UIApplication.shared.sendAction(
        try XCTUnwrap(command.action, file: file, line: line), to: input, from: command, for: nil),
      "Unhandled mention key \(String(reflecting: key))", file: file, line: line)
  }

  func testLateStructuredPasteAndCandidateStayWithTheirDraftAfterOpeningAChat() async throws {
    let navigation = MentionNavigationFixture()
    let workspace = try await navigation.workspace()
    addTeardownBlock { @MainActor in await workspace.close().value }
    let originalComposer = workspace.newComposer
    // Keep the old native editor mounted while its draft is no longer selected.
    // The callback must reach that owner rather than race SwiftUI's teardown.
    let host = UIHostingController(
      rootView: MentionComposerHarness(
        state: originalComposer, source: workspace.mentionTestSource))
    let window = try await mountMentionHost(host)
    addTeardownBlock { @MainActor in unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    try await focusMentionInput(input)
    input.insertText("@pl")
    try await waitForVisibleMentionCandidate(input, in: host.view)
    let retiredRow = try XCTUnwrap(mentionTable(in: host.view)?.visibleCells.first)
    let started = expectation(description: "Structured clipboard provider started")
    let delivery = DelayedProviderTasks(owner: self)
    let reference: MessageJSON = .object([
      "type": .string("chat_thread"), "threadId": .string(MentionNavigationFixture.thread(3)),
      "titleSnapshot": .string("Notes")
    ])
    let data = try JSONEncoder().encode(ChatDraftDocument(parts: [reference]))
    let provider = NSItemProvider()
    provider.registerDataRepresentation(
      forTypeIdentifier: ComposerAttributedDocument.pasteboardType, visibility: .all
    ) { callback in
      started.fulfill()
      return delivery.hold { callback(data, nil) }
    }
    input.paste(itemProviders: [provider])
    await fulfillment(of: [started], timeout: 3)
    workspace.selectChat(MentionNavigationFixture.thread(31))
    // Exercise the old callbacks after selecting another composer, independently
    // of when SwiftUI dismantles the old editor.
    XCTAssertTrue(retiredRow.accessibilityActivate())
    // The candidate and the paste are separate edits on the old input. Match the pasted reference.
    let pasted = expectation(
      forNotification: UITextView.textDidChangeNotification, object: input
    ) { _ in
      MainActor.assumeIsolated {
        ComposerAttributedDocument.inlineDocument(input.attributedText).parts.contains(reference)
      }
    }
    delivery.release()
    let result = await XCTWaiter.fulfillment(of: [pasted], timeout: executionTimeAllowance)
    guard result == .completed else {
      return XCTFail("Missing pasted reference notification. " + mentionState(input, in: host.view))
    }
    XCTAssertTrue(
      originalComposer.document.parts.contains(reference),
      "The original draft lost the pasted reference")
    try await eventually { mentionTable(in: host.view) == nil }
    XCTAssertFalse(workspace.selectedConversation?.composer.hasContent ?? true)
    XCTAssertNil(mentionTable(in: host.view))
  }
}

struct MentionSend: Decodable {
  let userMessage: ChatDraftDocument
  let clientEventId: String
  let hasTextContent: Bool
}

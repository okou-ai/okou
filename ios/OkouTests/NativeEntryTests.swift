import ChatData
import ChatDataTestSupport
import ChatDomain
import Observation
import SwiftUI
import Synchronization
import UniformTypeIdentifiers
import XCTest

@testable import Okou

@MainActor
final class NativeEntryTests: XCTestCase {
  private func focus(
    _ chat: ConversationStore, source: ComposerMentionSource? = nil, followup: String? = nil
  ) async throws -> ComposerTextView {
    let harness = MentionComposerHarness(conversation: chat, source: source, followup: followup)
    let (window, editor) = try await mountFocusedComposer(UIHostingController(rootView: harness))
    addTeardownBlock { @MainActor in unmount(window) }
    return editor
  }

  private func sendKey(
    _ key: String, modifiers: UIKeyModifierFlags = [], to view: ComposerTextView
  ) throws {
    let command = try XCTUnwrap(
      view.keyCommands?.first { $0.input == key && $0.modifierFlags == modifiers })
    let action = try XCTUnwrap(command.action)
    XCTAssertTrue(UIApplication.shared.sendAction(action, to: view, from: command, for: nil))
  }

  private func row(_ id: String, name: String) -> ChatThread {
    ChatThread(id: id, title: name, createdAt: .now, updatedAt: .now, sortAt: .now)
  }

  func testHardwareReturnConfirmsAMentionThenSendsOneMultilineMessage() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    let storage = AIDataSharingConsentStorage(
      apiBaseURL: fixture.http.baseURL, userID: "reader",
      directory: CacheTestDirectory(owner: self).url)
    let consent = AIDataSharingConsent(storage: storage, graph: chat.composer.store)
    addTeardownBlock { @MainActor in await consent.close().value }
    consent.grant()
    let source = ComposerMentionSource(threads: [row(storeThreadID, name: "Passport")])
    let harness = MentionComposerHarness(conversation: chat, source: source)
      .environment(\.aiDataSharingGate, AIDataSharingGate(consent: consent))
    let (window, input) = try await mountFocusedComposer(UIHostingController(rootView: harness))
    defer { unmount(window) }

    input.insertText("@Pass")
    try sendKey("\r", to: input)
    XCTAssertEqual(
      chat.composer.document.parts.compactMap { $0["threadId"]?.string }, [storeThreadID])
    input.insertText("first")
    input.insertText("\n")
    input.insertText("second")
    try sendKey("\r", modifiers: .shift, to: input)
    input.insertText("third")
    XCTAssertTrue(chat.draft.hasSuffix("first\nsecond\nthird"))
    try sendKey("\r", to: input)
    // Return has dispatched the send. End editing before yielding so simulator keyboard
    // layout cannot occupy the main actor during delivery or the next editor's first query.
    XCTAssertTrue(input.resignFirstResponder())
    try await waitForBusinessResult(watching: chat) { chat.history?.messages.isEmpty == false }
    let messages = fixture.state.value.withLock { $0.accepted.map(\.message.userMessage) }
    XCTAssertEqual(messages.count, 1)
    let sent = try XCTUnwrap(messages.first)
    XCTAssertEqual(sent.parts.compactMap { $0["threadId"]?.string }, [storeThreadID])
    XCTAssertTrue(sent.text.hasSuffix("first\nsecond\nthird"))
    XCTAssertTrue(chat.draft.isEmpty)
  }

  func testReturnConvertsTheSelectedChatIntoAnAddressableMessagePart() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    let source = ComposerMentionSource(threads: [row(storeThreadID, name: "Passport")])
    let view = try await focus(chat, source: source)
    view.insertText("参考 @Pass")
    try await eventually {
      chat.composer.editor.mentionSuggestions.first?.referenceID == storeThreadID
    }
    view.insertText("\n")
    XCTAssertEqual(
      chat.composer.document.parts.compactMap { $0["threadId"]?.string }, [storeThreadID])
    await chat.send()
    let sent = try XCTUnwrap(fixture.state.value.withLock { $0.accepted.first?.message })
    XCTAssertEqual(sent.userMessage.parts.compactMap { $0["titleSnapshot"]?.string }, ["Passport"])
    XCTAssertFalse(sent.userMessage.text.contains("@Pass"))
  }

  func testTabDeliversTheChosenBudgetChatAfterFileMatchesReorderIdenticalTitles() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    let source = ComposerMentionSource(threads: [
      row(storeThreadID, name: "Budget"), row(storeRunID, name: "Budget")
    ])
    let view = try await focus(chat, source: source)
    view.insertText("@Bu")
    let editor = chat.composer.editor
    try await eventually { editor.mentionSuggestions.count == 2 }
    let second = try XCTUnwrap(editor.mentionSuggestions.last)
    try sendKey(UIKeyCommand.inputDownArrow, to: view)

    // The computer returns a file above two identically named chats after keyboard selection.
    let estimate = ComposerMentionSuggestion(
      referenceID: AttachmentFlowFixture.fileID, title: "Budget.xlsx", kind: .file)
    editor.registerMentions(
      view, query: "Bu", suggestions: source.suggestions(for: "Bu", files: [estimate]))
    XCTAssertEqual(editor.mentionSuggestions.first?.title, "Budget.xlsx")
    try sendKey("\t", to: view)
    XCTAssertEqual(
      chat.composer.document.parts.compactMap { $0["threadId"]?.string }, [second.referenceID])
    XCTAssertNil(editor.mentionQuery)
    view.insertText("compare")
    await chat.send()
    let messages = fixture.state.value.withLock { $0.accepted.map(\.message.userMessage) }
    XCTAssertEqual(messages.count, 1)
    let delivered = try XCTUnwrap(messages.first)
    XCTAssertEqual(delivered.parts.compactMap { $0["threadId"]?.string }, [second.referenceID])
    XCTAssertTrue(delivered.text.contains("compare"))
  }

  func testConfirmingMarkedTextAndImmediatelyPressingReturnKeepsLiteralInput() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    let view = try await focus(chat, source: .init(threads: [row(storeThreadID, name: "旅行")]))
    view.insertText("@")
    view.setMarkedText("旅", selectedRange: NSRange(location: 1, length: 0))
    XCTAssertNotNil(view.markedTextRange)
    XCTAssertFalse(chat.composer.editor.handleMentionKey("\t", in: view))
    view.unmarkText()
    view.insertText("\n")
    try await eventually { view.markedTextRange == nil && chat.draft.contains("旅") }
    XCTAssertFalse(chat.composer.document.parts.contains { $0["threadId"] != nil })
    XCTAssertTrue(chat.draft.contains("@旅"))
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
  }

  func testReturnAndALateTapCannotUseAChatDisplacedByMatchingFiles() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    let source = ComposerMentionSource(threads: [
      row(storeThreadID, name: "Meals"), row(storeRunID, name: "Menus")
    ])
    let view = try await focus(chat, source: source)
    view.insertText("@Me")
    let editor = chat.composer.editor
    try await eventually { editor.mentionSuggestions.count == 2 }
    let previous = try XCTUnwrap(editor.mentionSuggestions.last)
    try sendKey(UIKeyCommand.inputDownArrow, to: view)
    let folders = (1...8).map {
      ComposerMentionSuggestion(
        referenceID: AttachmentFlowFixture.fileID, title: "Menu \($0)", kind: .directory)
    }
    editor.registerMentions(
      view, query: "Me", suggestions: source.suggestions(for: "Me", files: folders))
    XCTAssertFalse(editor.mentionSuggestions.contains(previous))
    XCTAssertFalse(editor.handleMentionKey("\r", in: view))
    XCTAssertEqual(chat.draft, "@Me")
    try sendKey(UIKeyCommand.inputEscape, to: view)
    view.insertText(" later")
    editor.insertMention(previous)
    XCTAssertEqual(chat.draft, "@Me later")
    XCTAssertNil(editor.mentionQuery)
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
  }

  func testTypingAfterFailedSendSyncStillEditsTheSelectedLocalText() async throws {
    let fixture = AttachmentFlowFixture(failSend: true)
    let storage = ChatDraftStorage(
      scope: fixture.http.memberScope, directory: CacheTestDirectory(owner: self).url)
    let original = try liveDraft("Submit PR, verify on device", revision: 1)
    fixture.state.value.withLock { $0.draft = original }
    let chat = fixture.conversation(storage: storage)
    defer { chat.close() }
    await chat.composer.synchronize()
    await chat.send()
    XCTAssertTrue(try XCTUnwrap(chat.pending.first).needsRetry)

    let input = try await focus(chat)
    input.insertText("verify on device")
    input.selectedRange = (input.text as NSString).range(of: "device")
    let web = try liveDraft("Submit PR 🚀", revision: 2, marker: "b")
    fixture.state.value.withLock { $0.draft = web }
    await chat.composer.synchronize()
    try await eventually { input.text == "Submit PR 🚀\n\nverify on device" }
    input.insertText("iPhone")
    XCTAssertEqual(chat.draft, "Submit PR 🚀\n\nverify on iPhone")
  }

  func testCutCopiesOnlyTheSelectedReferenceAndPreservesTheUnselectedOne() async throws {
    preserveNativePasteboard(for: self)
    let server = DraftServer(
      remote: ComposerDraft(document: MentionNavigationFixture.inlineReferenceDraft))
    let draft = server.composer()
    defer { draft.close() }
    await draft.synchronize()
    let host = UIHostingController(rootView: MentionComposerHarness(draft: draft))
    let (window, input) = try await mountFocusedComposer(host)
    defer { unmount(window) }
    let range = (input.text as NSString).range(of: "\u{fffc}")
    _ = try XCTUnwrap(range.location == NSNotFound ? nil : range)
    input.selectedRange = range
    input.cut(nil)
    let bytes = try XCTUnwrap(
      UIPasteboard.general.data(forPasteboardType: ComposerAttributedDocument.pasteboardType))
    let copied = try JSONDecoder().decode(ChatDraftDocument.self, from: bytes)
    XCTAssertEqual(
      copied.parts.compactMap { $0["threadId"]?.string }, [MentionNavigationFixture.thread(31)])
    XCTAssertEqual(
      draft.document.parts.compactMap { $0["threadId"]?.string },
      [MentionNavigationFixture.thread(30)])
    XCTAssertTrue(draft.text.hasSuffix("after 🌷"))
  }

  func testTappingTheCompactFollowupOpensAnEmptyDraftUntilUseIsTapped() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    let prompt =
      "Turn this into a slide deck with detailed speaker notes for the board and a checklist "
      + "covering the dates and owners for the entire rollout."
    let host = UIHostingController(
      rootView: MentionComposerHarness(conversation: chat, followup: prompt))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }
    let input = try XCTUnwrap(mentionInputs(in: host.view).first)
    let hint = try XCTUnwrap(input.followupHint)
    try await eventually { !hint.isHidden }
    host.view.layoutIfNeeded()

    // Tap the trailing end of a long hint, where the compact chip used to accept it.
    let container = try XCTUnwrap(input.superview)
    let trailing = CGPoint(
      x: container.bounds.maxX - OkouControl.minimumTarget / 2, y: container.bounds.midY)
    func openDraft() async throws {
      try await eventually {
        container.hitTest(trailing, with: nil)?.accessibilityIdentifier == "expand-message-input"
      }
      let target = try XCTUnwrap(container.hitTest(trailing, with: nil) as? UIControl)
      XCTAssertTrue(target.isEnabled)
      target.sendActions(for: .touchUpInside)
      XCTAssertTrue(input.isFirstResponder)
      XCTAssertEqual(chat.draft, "")
      try await eventually {
        hint.hitTest(hint.useButton.center, with: nil)?.accessibilityIdentifier == "accept-followup"
      }
    }

    try await openDraft()
    // Dismissing and reopening the hint must still require an explicit Use tap.
    XCTAssertTrue(input.resignFirstResponder())
    try await openDraft()
    // Tapping the line above the inline target must leave the suggestion unaccepted.
    let use = try XCTUnwrap(hint.hitTest(hint.useButton.center, with: nil) as? UIControl)
    XCTAssertTrue(use.isEnabled)
    let above = CGPoint(x: use.center.x, y: try XCTUnwrap(input.font).lineHeight / 2)
    (container.hitTest(above, with: nil) as? UIControl)?.sendActions(for: .touchUpInside)
    XCTAssertEqual(chat.draft, "")
    use.sendActions(for: .touchUpInside)
    XCTAssertEqual(chat.draft, prompt)
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
  }

  func testAcceptingAFollowupWithTabEditsTheDraftWithoutSendingIt() async throws {
    let fixture = AttachmentFlowFixture()
    let chat = fixture.conversation()
    defer { chat.close() }
    let input = try await focus(chat, followup: "What changed?")
    try sendKey("\t", to: input)
    XCTAssertEqual(chat.draft, "What changed?")
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
    XCTAssertFalse(input.acceptFollowup())
  }

  func testPastingTheSamePhotoProviderTwiceProducesOneUploadAndKeepsTheCaption() async throws {
    // Give the native paste bridge an existing file so provider delivery needs no image encoding.
    let size = CGSize(width: 240, height: 180)
    let bytes = UIGraphicsImageRenderer(size: size).pngData { context in
      UIColor.green.setFill()
      context.fill(CGRect(origin: .zero, size: size))
    }
    let file = try CacheTestDirectory(owner: self).file("photo.png", contents: bytes)
    let image = NSItemProvider()
    image.suggestedName = file.lastPathComponent
    image.registerFileRepresentation(
      forTypeIdentifier: UTType.png.identifier, fileOptions: .openInPlace, visibility: .all
    ) { complete in
      complete(file, false, nil)
      return nil
    }
    let upload = DraftRequest(expectation(description: "Pasted photo reached storage"))
    let photo = ChatAttachment(
      id: AttachmentFlowFixture.fileID, filename: file.lastPathComponent,
      contentType: "image/png", size: bytes.count, url: "artifact://photo")
    let fixture = AttachmentFlowFixture(storage: { await upload.intercept() }, attachment: photo)
    let chat = fixture.conversation()
    defer {
      upload.release()
      chat.close()
    }
    let view = try await focus(chat)
    view.insertText("identify")
    view.paste(itemProviders: [image, image])
    await fulfillment(of: [upload.sent], timeout: 3)
    XCTAssertEqual(view.text, "identify")
    upload.release()
    try await waitForBusinessResult(watching: chat.composer) {
      chat.attachmentDraft.isReady && !chat.attachmentDraft.items.isEmpty
    }
    XCTAssertEqual(chat.attachmentDraft.uploaded, [photo])
    XCTAssertEqual(chat.attachmentDraft.items.count, 1)
    XCTAssertEqual(chat.draft, "identify")
    XCTAssertEqual(fixture.state.value.withLock { $0.preparations.count }, 1)
    XCTAssertEqual(fixture.state.value.withLock { $0.uploads }, 1)
  }

  func testAWorkflowTabUsesTheCommandNameInsteadOfItsDisplayTitle() async throws {
    let fixture = AttachmentFlowFixture(workflows: { _ in
      .init(body: #"[{"id":"w1","name":"morning","displayName":"Briefing"}]"#)
    })
    let catalog = ComposerWorkflowSource(
      client: fixture.http.client, didFail: { XCTFail($0.localizedDescription) })
    let chat = fixture.conversation(workflowSource: catalog)
    defer {
      chat.close()
      catalog.close()
    }
    let input = try await focus(chat)
    input.insertText("/mor")
    let suggestions = chat.composer.editor.workflows
    try await waitForBusinessResult { suggestions.matches.first?.name == "morning" }
    try sendKey("\t", to: input)
    XCTAssertEqual(chat.draft, "/morning ")
    XCTAssertTrue(try fixture.sentMessages().isEmpty)
  }

  func testIdenticallyNamedCommandsRequireExplicitSelectionBeforeReturn() async throws {
    let fixture = AttachmentFlowFixture(workflows: { _ in
      .init(
        body:
          #"[{"id":"w1","name":"report","displayName":"Europe"},{"id":"w2","name":"report","displayName":"Asia"}]"#
      )
    })
    let catalog = ComposerWorkflowSource(
      client: fixture.http.client, didFail: { XCTFail($0.localizedDescription) })
    let chat = fixture.conversation(workflowSource: catalog)
    defer {
      chat.close()
      catalog.close()
    }
    let input = try await focus(chat)
    input.insertText("/rep")
    let suggestions = chat.composer.editor.workflows
    try await waitForBusinessResult { suggestions.matches.count == 2 }
    XCTAssertEqual(suggestions.matches.map(\.name), ["report", "report"])
    XCTAssertFalse(suggestions.handleKey("\r", in: input))
    XCTAssertEqual(chat.draft, "/rep")
    try sendKey(UIKeyCommand.inputDownArrow, to: input)
    try sendKey("\r", to: input)
    XCTAssertEqual(chat.draft, "/report ")
  }

  func testANewSlashQueryOwnsTabWhenTheOriginalLookupFinishesLate() async throws {
    let request = DraftRequest(expectation(description: "Loading commands"))
    let fixture = AttachmentFlowFixture(workflows: { _ in
      await request.intercept()
      return .init(body: #"[{"id":"w1","name":"budget"},{"id":"w2","name":"bundle"}]"#)
    })
    let catalog = ComposerWorkflowSource(
      client: fixture.http.client, didFail: { XCTFail($0.localizedDescription) })
    let chat = fixture.conversation(workflowSource: catalog)
    defer {
      request.release()
      chat.close()
      catalog.close()
    }
    let view = try await focus(chat)
    view.insertText("/bu")
    await fulfillment(of: [request.sent], timeout: 3)
    view.insertText("n")
    XCTAssertEqual(chat.draft, "/bun")
    let suggestions = chat.composer.editor.workflows
    let rowsChanged = expectation(description: "Workflow suggestions changed after typing /bun")
    // Observe before releasing the response. The table registers its rows before UIKit finishes
    // layout, and the main run loop may stay busy long after Tab can use those rows.
    let pending = withObservationTracking {
      suggestions.matches
    } onChange: {
      rowsChanged.fulfill()
    }
    XCTAssertTrue(pending.isEmpty)
    request.release()
    await fulfillment(of: [rowsChanged], timeout: 3)
    XCTAssertEqual(suggestions.matches.map(\.name), ["bundle"])
    try sendKey("\t", to: view)
    XCTAssertEqual(chat.draft, "/bundle ")
  }
}

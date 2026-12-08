import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class QuotedFollowupTests: XCTestCase {
  func testRemovingQuotesKeepsNativeTypingInTheRemainingDraft() async throws {
    let fixture = AttachmentFlowFixture()
    let conversation = fixture.conversation()
    defer { conversation.close() }
    conversation.draft = "Keep the ordinary draft."
    let message = output("Selected passage")
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: NSRange(location: 0, length: message.text.utf16.count)))
    let first = try XCTUnwrap(conversation.composer.addFeedback(selection))
    let last = try XCTUnwrap(conversation.composer.addFeedback(selection))
    let host = UIHostingController(rootView: MentionComposerHarness(state: conversation.composer))
    let window = try await mountMentionHost(host)
    defer { unmount(window) }

    for (index, id) in [first, last].enumerated() {
      let input = try XCTUnwrap(
        mentionInputs(in: host.view).first {
          $0.accessibilityIdentifier == "feedback-note-\(id)"
        })
      try await focusMentionInput(input)
      input.insertText("Discard this note.")
      input.setMarkedText("拼音", selectedRange: NSRange(location: 2, length: 0))
      conversation.composer.removeFeedback(id)
      let expected = "Keep the ordinary draft." + (index == 0 ? "" : " Edited.")
      try await eventually(message: mentionInputStatus(input)) { input.text == expected }
      XCTAssertTrue(input.isFirstResponder)
      input.selectedRange = NSRange(location: input.text.utf16.count, length: 0)
      input.insertText(index == 0 ? " Edited." : " Continue.")
    }

    await conversation.send()
    let data = try XCTUnwrap(fixture.state.value.withLock { $0.messages.first })
    let sent = try JSONDecoder().decode(QuotedSend.self, from: data)
    XCTAssertEqual(
      sent.userMessage,
      ChatDraftDocument(parts: [
        .object([
          "type": .string("text"),
          "text": .string("Keep the ordinary draft. Edited. Continue.")
        ])
      ]))
  }

  func testNativeQuoteActionFocusesANoteWithUndoAndMarkedText() async throws {
    let text = "👋 **First paragraph.**\n\nSelected 🌷 é passage.\n\nLast paragraph."
    let payload = try JSONEncoder().encodeString(["content": text])
    let fixture = ConversationHistoryFixture(rows: [
      """
      {"id":"\(ConversationHistoryFixture.id(1))","chatThreadId":"\(ConversationHistoryFixture.threadID)","seqId":1,"eventType":"output.message","createdAt":"2026-10-20T10:00:00Z","payload":\(payload)}
      """
    ])
    let conversation = fixture.conversation()
    defer { conversation.close() }
    conversation.draft = "Keep the ordinary draft."
    await conversation.refresh()
    let message = try XCTUnwrap(conversation.messages.first)
    let composerHost = UIHostingController(
      rootView: MentionComposerHarness(state: conversation.composer))
    let host = UIViewController()
    host.addChild(composerHost)
    let composerView = try XCTUnwrap(composerHost.view)
    composerView.frame = host.view.bounds
    composerView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    host.view.addSubview(composerView)
    composerHost.didMove(toParent: host)
    let window = try await mountNativeHost(host) { window in
      mentionInputs(in: composerView).first?.window === window
    }
    defer { unmount(window) }
    // Exercise the production selection action without waiting for a transcript viewport.
    let cell = MessageSelectionCell(
      frame: CGRect(x: 0, y: 0, width: host.view.bounds.width, height: 140))
    cell.message = message
    cell.quote = conversation.quote
    let selection = UITextView()
    selection.isEditable = false
    selection.isSelectable = true
    selection.text = "👋 First paragraph.\n\nSelected 🌷 é passage.\n\nLast paragraph."
    host.view.addSubview(cell)
    cell.showPrefetchedContent(selection)
    XCTAssertTrue(selection.window === window)
    XCTAssertTrue(selection.becomeFirstResponder())
    let document = try XCTUnwrap(
      selection.textRange(from: selection.beginningOfDocument, to: selection.endOfDocument))
    let visible = try XCTUnwrap(selection.text(in: document))
    let range = (visible as NSString).range(of: "Selected 🌷 é passage.")
    let start = try XCTUnwrap(
      selection.position(from: selection.beginningOfDocument, offset: range.location))
    let end = try XCTUnwrap(selection.position(from: start, offset: range.length))
    selection.selectedTextRange = selection.textRange(from: start, to: end)
    let quote = try XCTUnwrap(cell.quoteAction())
    let noteLabel = "Ask or comment on this quote"
    let noteFocused = expectation(
      forNotification: UITextView.textDidBeginEditingNotification, object: nil
    ) { notification in
      guard let note = notification.object as? ComposerTextView else { return false }
      return MainActor.assumeIsolated {
        note.window === window && note.accessibilityLabel == noteLabel
      }
    }
    let control = UIControl()
    control.addAction(quote, for: .primaryActionTriggered)
    let quotedAt = ContinuousClock.now
    control.sendActions(for: .primaryActionTriggered)
    let focusResult = await XCTWaiter.fulfillment(of: [noteFocused], timeout: 3)
    let note = try XCTUnwrap(
      focusResult == .completed
        ? textViews(in: window).first { $0.accessibilityLabel == noteLabel && $0.isFirstResponder }
        : nil,
      "Quote note focus: \(focusResult). "
        + quoteFocusStatus(in: window, selection: selection, composer: conversation.composer))
    print(
      "Quote selection attached directly; note focus began after \(quotedAt.duration(to: .now))")
    note.insertText("Explain this.")
    try await eventually { note.text == "Explain this." }
    note.undoManager?.undo()
    try await eventually { note.text.isEmpty }
    note.setMarkedText("拼音", selectedRange: NSRange(location: 2, length: 0))
    try await eventually { note.markedTextRange != nil }
    note.unmarkText()
    try await eventually { note.text == "拼音" }
    XCTAssertTrue(note.isFirstResponder)
    let ordinary = try XCTUnwrap(
      textViews(in: composerView).first {
        $0.accessibilityIdentifier == "message-input" && $0.text == "Keep the ordinary draft."
      })
    XCTAssertEqual(ordinary.text, "Keep the ordinary draft.")
    XCTAssertNil(host.presentedViewController)
    XCTAssertNil(composerHost.presentedViewController)
    await conversation.send()
    let data = try XCTUnwrap(fixture.requests.sentMessages.withLock { $0.first })
    let sent = try JSONDecoder().decode(QuotedSend.self, from: data)
    let read = try JSONDecoder().decode(
      ChatUserMessage.self, from: JSONEncoder().encode(sent.userMessage))
    let feedback = try XCTUnwrap(read.parts.first { $0.type == "feedback" })
    XCTAssertEqual(feedback.quote, "Selected 🌷 é passage.")
    XCTAssertEqual(feedback.eventId, ConversationHistoryFixture.id(1))
    XCTAssertEqual(feedback.note?.map(\.displayText).joined(), "拼音")
  }

  func testNativeQuoteAndForkExpandInlineCodeChipsInsteadOfReplacementCharacters() async throws {
    let baseURL = try XCTUnwrap(URL(string: "https://quotes.invalid"))
    let text = "Keep `first_chip`. Read `chat_threads` and drop `agent_runs` safely."
    let message = ChatMessage(
      id: "assistant-event", role: .assistant, text: text, createdAt: Date(), runID: "run-1",
      isQueued: false, isError: false)
    let bodyHost = UIHostingController(
      rootView: MessageBodyView(
        text: text, baseURL: baseURL, markdown: MessageMarkdownCache(baseURL: baseURL)))
    let host = UIViewController()
    host.addChild(bodyHost)
    let cell = MessageSelectionCell(frame: CGRect(x: 0, y: 0, width: 390, height: 180))
    cell.message = message
    var quoted: ChatFeedbackSelection?
    var forked: ChatFeedbackSelection?
    cell.quote = { quoted = $0 }
    cell.fork = { forked = $0 }
    host.view.addSubview(cell)
    cell.showPrefetchedContent(try XCTUnwrap(bodyHost.view))
    bodyHost.didMove(toParent: host)

    func selectPassage() -> (UIView & UITextInput, UITextRange)? {
      for case let input as (UIView & UITextInput) in nativeViews(in: cell) {
        let beginning = input.beginningOfDocument
        guard let document = input.textRange(from: beginning, to: input.endOfDocument),
          let visible = input.text(in: document)
        else { continue }
        let rawPassage = (visible as NSString).range(of: "Read \u{FFFC} and drop \u{FFFC} safely.")
        guard rawPassage.location != NSNotFound,
          let lower = input.position(from: beginning, offset: rawPassage.location),
          let upper = input.position(from: beginning, offset: NSMaxRange(rawPassage)),
          let range = input.textRange(from: lower, to: upper)
        else { continue }
        return (input, range)
      }
      return nil
    }

    let window = try await mountNativeHost(host) { _ in selectPassage() != nil }
    defer { unmount(window) }

    let (input, range) = try XCTUnwrap(selectPassage())
    XCTAssertTrue(input.becomeFirstResponder())
    input.selectedTextRange = range

    let quoteAction = try XCTUnwrap(cell.quoteAction())
    let quoteControl = UIControl()
    quoteControl.addAction(quoteAction, for: .primaryActionTriggered)
    quoteControl.sendActions(for: .primaryActionTriggered)

    let expectedQuote = "Read chat_threads and drop agent_runs safely."
    let expectedRange = NSRange(
      location: ("Keep first_chip. " as NSString).length,
      length: (expectedQuote as NSString).length)
    let quotedSelection = try XCTUnwrap(quoted)
    XCTAssertEqual(quotedSelection.quote, expectedQuote)
    XCTAssertEqual(quotedSelection.range, expectedRange)

    XCTAssertTrue(input.becomeFirstResponder())
    input.selectedTextRange = range
    let forkAction = try XCTUnwrap(cell.forkAction())
    let forkControl = UIControl()
    forkControl.addAction(forkAction, for: .primaryActionTriggered)
    forkControl.sendActions(for: .primaryActionTriggered)

    let forkedSelection = try XCTUnwrap(forked)
    XCTAssertEqual(forkedSelection, quotedSelection)
  }

  func testQuotedOnlyRetryKeepsItsCanonicalSourceAndTheNextDraft() async throws {
    let fixture = AttachmentFlowFixture(failSend: true)
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let message = output("Prefix 🌷 selected passage")
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: (message.text as NSString).range(of: "selected passage")))
    conversation.composer.addFeedback(selection)
    await conversation.send()
    let pending = try XCTUnwrap(conversation.pending.first)
    conversation.draft = "New work while retrying"
    await conversation.retry(pending)
    let writes = fixture.state.value.withLock { $0.messages }
    XCTAssertEqual(writes.count, 2)
    let first = try JSONDecoder().decode(QuotedSend.self, from: XCTUnwrap(writes.first))
    let retried = try JSONDecoder().decode(QuotedSend.self, from: XCTUnwrap(writes.last))
    XCTAssertTrue(first.hasTextContent)
    XCTAssertEqual(first.clientEventId, retried.clientEventId)
    XCTAssertEqual(first.userMessage, ChatDraftDocument(parts: [selection.part]))
    XCTAssertEqual(retried.userMessage, first.userMessage)
    XCTAssertEqual(conversation.draft, "New work while retrying")
  }

  func testQuoteCommandRejectsForeignStaleAndClosedSourcesBeforeSending() async throws {
    let text = "Café status. Review the final evidence."
    let payload = try JSONEncoder().encodeString(["content": text])
    let fixture = ConversationHistoryFixture(rows: [
      """
      {"id":"\(ConversationHistoryFixture.id(1))","chatThreadId":"\(ConversationHistoryFixture.threadID)","seqId":1,"eventType":"output.message","createdAt":"2026-10-20T10:00:00Z","payload":\(payload)}
      """
    ])
    let conversation = fixture.conversation()
    defer { conversation.close() }
    await conversation.refresh()
    let message = try XCTUnwrap(conversation.messages.first)
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: (message.text as NSString).range(of: "Review the final evidence")))

    let unrelatedFixture = AttachmentFlowFixture()
    let unrelated = unrelatedFixture.conversation()
    defer { unrelated.close() }
    unrelated.quote(selection)
    XCTAssertFalse(unrelated.composer.hasContent)

    // Canonically equal text can have different UTF-16 offsets in a stale selection.
    let stale = ChatMessage(
      id: message.id, role: .assistant,
      text: text.replacingOccurrences(of: "Café", with: "Cafe\u{0301}"),
      createdAt: message.createdAt, isQueued: false, isError: false)
    XCTAssertEqual(stale.text, message.text)
    XCTAssertNotEqual(stale.text.utf16.count, message.text.utf16.count)
    conversation.quote(
      try XCTUnwrap(
        ChatFeedbackSelection(
          message: stale, range: (stale.text as NSString).range(of: "Review the final evidence"))))
    XCTAssertFalse(conversation.composer.hasContent)

    conversation.quote(selection)
    await conversation.send()
    let data = try XCTUnwrap(fixture.requests.sentMessages.withLock { $0.first })
    let sent = try JSONDecoder().decode(QuotedSend.self, from: data)
    XCTAssertEqual(sent.userMessage, ChatDraftDocument(parts: [selection.part]))
    XCTAssertFalse(conversation.composer.hasContent)
    conversation.close()
    conversation.quote(selection)
    XCTAssertFalse(conversation.composer.hasContent)
  }

  private struct QuotedSend: Decodable {
    let clientEventId: String
    let userMessage: ChatDraftDocument
    let hasTextContent: Bool
  }

  private func output(_ text: String) -> ChatMessage {
    ChatMessage(
      id: "assistant-event", role: .assistant, text: text, createdAt: Date(), isQueued: false,
      isError: false)
  }
  private func quoteFocusStatus(
    in window: UIWindow, selection: UIView & UITextInput, composer: ComposerDraftStore
  ) -> String {
    let feedbackIDs = composer.editorBlocks.filter(\.isFeedback).map(\.id)
    let inputs = textViews(in: window).map { input in
      let current = (input as? ComposerTextView)?.isCurrent()
      return [
        "id=\(input.accessibilityIdentifier ?? "none")",
        "label=\(input.accessibilityLabel ?? "none")",
        "attached=\(input.window === window)",
        "firstResponder=\(input.isFirstResponder)",
        "editable=\(input.isEditable)",
        "current=\(current?.description ?? "n/a")"
      ].joined(separator: ", ")
    }
    return """
      After the native quote focus wait:
      Window is key: \(window.isKeyWindow)
      Transcript is attached: \(selection.window === window)
      Transcript is first responder: \(selection.isFirstResponder)
      Transcript has selection: \(selection.selectedTextRange?.isEmpty == false)
      Feedback block IDs: \(feedbackIDs)
      Pending focus block: \(composer.focusRequest?.blockID.uuidString ?? "none")
      Native text views: \(inputs)
      """
  }

  private func textViews(in view: UIView) -> [UITextView] {
    if let input = view as? UITextView { return [input] }
    return view.subviews.flatMap { textViews(in: $0) }
  }
}

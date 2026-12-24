import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class QuotedFollowupTests: XCTestCase {
  func testQuotingInlineCodePreservesOrderNumbersAndFullCommitIDs() async throws {
    let cache = MessageMarkdownCache(baseURL: try XCTUnwrap(URL(string: "https://chat.invalid")))
    let first = "20261224000123456789"
    let second = "20261224987654321000"
    let commit = "ec1d71f8efbfafff8a876b59dbafec43beadb02b"
    let message = output("Orders `\(first)` and `\(second)` in `\(commit)`")
    let content = await cache.content(for: message.text)
    let parser = PreparedMessageParser(content: content, drawsInlineCode: true)
    let rendered = try parser.attributedString(for: message.text)
    let visible = String(rendered.characters)
    XCTAssertEqual(visible, "Orders \(first) and \(second) in \(commit)")

    let selection = try XCTUnwrap(
      ChatFeedbackSelection(
        message: message, range: (visible as NSString).range(of: second), visibleText: visible))
    XCTAssertEqual(selection.quote, second)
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
    XCTAssertEqual(first.clientEventId, pending.id)
    XCTAssertEqual(retried.clientEventId, pending.id)
    XCTAssertTrue(retried.hasTextContent)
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
    XCTAssertTrue(unrelatedFixture.state.value.withLock { $0.messages.isEmpty })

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
    XCTAssertEqual(fixture.requests.sentMessages.withLock { $0.count }, 1)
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
}

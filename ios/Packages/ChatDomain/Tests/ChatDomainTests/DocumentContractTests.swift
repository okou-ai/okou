import ChatDomain
import Foundation
import XCTest

final class DocumentContractTests: XCTestCase {
  private func data(_ parts: String) -> Data {
    Data("{\"version\":1,\"parts\":[\(parts)]}".utf8)
  }

  private func transcript(_ parts: String) throws -> ChatHistory {
    let message = try JSONDecoder().decode(ChatUserMessage.self, from: data(parts))
    let prompt = ChatEvent(
      id: "request", createdAt: .now, eventType: .inputPrompt,
      payload: .init(userMessage: message))
    return try ChatEventProjection.history(rows: [prompt])
  }

  func testUnknownPartsSurviveDraftStorageButDoNotHideReadableHistory() throws {
    let future = #"{"type":"future","value":{"nested":[12.125,null,true]}}"#
    let text = #"{"type":"text","text":"Hello 🌷"}"#
    for parts in [future, #"{"type":"feedback","quote":"Hello","note":[\#(future)]}"#] {
      let draft = try JSONDecoder().decode(ChatDraftDocument.self, from: data(parts))
      XCTAssertFalse(draft.isSupported)
      let saved = try JSONEncoder().encode(draft)
      XCTAssertEqual(try JSONDecoder().decode(ChatDraftDocument.self, from: saved), draft)
    }
    let message = try XCTUnwrap(
      transcript(
        """
        \(text),\(future),{"type":"source","kind":"future","source":42},
        {"type":"additional_info","text":"private"},
        {"type":"text","text":"!"},{"type":"source","kind":"slack","href":"https://example.slack.com/archives/C1/p1"}
        """
      ).messages.first)
    XCTAssertEqual(message.text, "Hello 🌷!")
    XCTAssertEqual(message.userMessage?.annotation?.kind, "slack")
    XCTAssertTrue(try transcript(future).messages.isEmpty)
    XCTAssertThrowsError(
      try transcript(#"{"type":"file","filenameSnapshot":"a","contentType":"text/plain"}"#))
  }

  func testRichEditingAndVoiceInsertionPreserveFileAndReferenceIdentityAcrossSend() throws {
    let parts = """
      {"type":"text","text":"  Hello "},
      {"type":"chat_thread","threadId":"thread","titleSnapshot":"Source"},
      {"type":"text","text":"🌷 world  "},
      {"type":"file","fileId":"original","filenameSnapshot":"readme.txt","contentType":"text/plain"}
      """
    var draft = try JSONDecoder().decode(ChatDraftDocument.self, from: data(parts))
    let anchors = [draft.parts[1], draft.parts[3]]
    draft.replaceText("  Hello 🌷 朋友  ")
    draft.appendVoiceClip("first")
    draft.appendVoiceClip("second")
    let trimmed = draft.trimmingWhitespace()
    XCTAssertEqual(trimmed.text, "Hello 🌷 朋友")
    XCTAssertEqual(trimmed.voiceClipIDs, ["first", "second"])
    XCTAssertEqual(trimmed.parts.first?["type"]?.string, "voice")
    let saved = try JSONEncoder().encode(trimmed)
    XCTAssertEqual(try JSONDecoder().decode(ChatDraftDocument.self, from: saved), trimmed)
    let message = try JSONDecoder().decode(ChatUserMessage.self, from: saved)
    XCTAssertEqual(try message.attachments().map(\.id), ["first", "second", "original"])
    draft.removeVoiceClips()
    draft.replaceText("")
    XCTAssertEqual(draft.parts, anchors)
  }

  func testMixedRecordingsRemainPlayableWithoutDuplicatingSpokenTextInCopy() throws {
    let history = try transcript(
      """
      {"type":"voice","clips":[{"fileId":"one"},{"fileId":"two"}]},
      {"type":"text","text":"Open "},{"type":"template","titleSnapshot":"Slides"},
      {"type":"file","fileId":"one","filenameSnapshot":"Original.m4a","contentType":"audio/mp4"},
      {"type":"voice","clips":[{"fileId":"three"}]}
      """)
    let message = try XCTUnwrap(history.messages.first)
    XCTAssertEqual(
      message.attachments.filter(\.isVoiceRecording).map(\.id), ["one", "two", "three"])
    XCTAssertEqual(
      message.attachments.filter { !$0.isVoiceRecording }.map(\.filename), ["Original.m4a"])
    XCTAssertEqual(message.copyText, "Open Slides")
  }

  func testQuoteUsesTheSelectedOccurrenceAndRefusesBrokenUnicodeOrForeignRoles() throws {
    let visible = "🌷 café 🌷 café"
    let text = "**🌷 café** 🌷 café"
    let range = (visible as NSString).range(of: "🌷 café", options: .backwards)
    func message(_ role: ChatMessage.Role) -> ChatMessage {
      ChatMessage(
        id: "answer", role: role, text: text, createdAt: Date(), isQueued: false, isError: false)
    }
    let selection = try XCTUnwrap(
      ChatFeedbackSelection(message: message(.assistant), range: range, visibleText: visible))
    let draft = ChatDraftDocument(parts: [selection.part])
    let request = try JSONDecoder().decode(ChatUserMessage.self, from: JSONEncoder().encode(draft))
    try request.validate()
    XCTAssertEqual(request.parts.first?.eventId, "answer")
    XCTAssertEqual(request.parts.first?.range?.start, range.location)
    XCTAssertEqual(request.parts.first?.quote, "🌷 café")
    XCTAssertEqual(selection.text, text)
    for role in [ChatMessage.Role.user, .system] {
      XCTAssertNil(
        ChatFeedbackSelection(message: message(role), range: range, visibleText: visible))
    }
    XCTAssertNil(
      ChatFeedbackSelection(
        message: message(.assistant), range: NSRange(location: 1, length: 1), visibleText: visible))
  }
}

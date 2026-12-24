import ChatDomain
import XCTest

@testable import Okou

@MainActor
final class ComposerAttributedDocumentTests: XCTestCase {
  func testLongUnicodeDraftCanBeEditedInTheMiddleAndCleared() {
    let paragraph = String(repeating: "检查日志 👩🏽‍💻 café\n", count: 1_000)
    let pasted = ComposerAttributedDocument.document(
      NSAttributedString(string: paragraph + paragraph), preserving: ChatDraftDocument())
    XCTAssertEqual(pasted.text, paragraph + paragraph)

    let replacement = paragraph + "第二部分\n" + paragraph
    let edited = ComposerAttributedDocument.document(
      NSAttributedString(string: replacement), preserving: pasted)
    XCTAssertEqual(
      edited.parts, [.object(["type": .string("text"), "text": .string(replacement)])])

    let cleared = ComposerAttributedDocument.document(
      NSAttributedString(string: ""), preserving: edited)
    XCTAssertEqual(cleared, ChatDraftDocument())
  }

  func testEquivalentTextPreservesUnrecognizedDraftFields() {
    let original = ChatDraftDocument(parts: [
      .object(["type": .string("text"), "text": .string("café"), "extra": .string("keep")])
    ])
    let edited = ComposerAttributedDocument.document(
      NSAttributedString(string: "cafe\u{301}"), preserving: original)
    XCTAssertEqual(edited, original)
  }

  func testTypingInAnEmptyEditorKeepsHiddenContext() {
    let context: MessageJSON = .object([
      "type": .string("additional_info"), "text": .string("Selected files")
    ])
    let edited = ComposerAttributedDocument.document(
      NSAttributedString(string: "Summarize"), preserving: ChatDraftDocument(parts: [context]))
    XCTAssertEqual(
      edited.parts, [context, .object(["type": .string("text"), "text": .string("Summarize")])])
  }

  func testReplacingPlainTextWithAProjectKeepsItsIdentity() {
    let typed = ChatDraftDocument(parts: [
      .object(["type": .string("text"), "text": .string("@Notes")])
    ])
    let mentioned = ChatDraftDocument(parts: [
      .object([
        "type": .string("project"), "projectId": .string(UUID().uuidString),
        "nameSnapshot": .string("Notes")
      ])
    ])
    let edited = ComposerAttributedDocument.document(
      ComposerAttributedDocument.attributed(mentioned), preserving: typed)
    XCTAssertEqual(edited, mentioned)
  }
}

import ChatDomain
import XCTest

final class EditableMessageTests: XCTestCase {
  private let studio = "db40889f-5909-4f44-928d-b21cc19bef23"
  private func decode(_ parts: String) throws -> ChatDraftDocument {
    try JSONDecoder().decode(
      ChatDraftDocument.self, from: Data("{\"version\":1,\"parts\":[\(parts)]}".utf8))
  }

  func testTypingTheNameOfAMentionedMachineDoesNotGiveTheTypedCopyItsIdentity() throws {
    var draft = try decode(
      """
      {"type":"text","text":"@Studio","remoteDeviceId":"\(studio)"},
      {"type":"text","text":" @Studio"}
      """)
    draft.replaceText(" @Studio check this")
    let sent = try JSONDecoder().decode(ChatDraftDocument.self, from: JSONEncoder().encode(draft))
    XCTAssertEqual(
      sent.parts,
      [
        .object([
          "type": .string("remote_device"), "deviceId": .string(studio),
          "nameSnapshot": .string("Studio")
        ]),
        .object(["type": .string("text"), "text": .string(" @Studio check this")])
      ])
  }

  func testAQuotedDeviceSurvivesAnEditOutsideTheQuote() throws {
    var reply = try decode(
      """
      {"type":"feedback","quote":"use this","note":[{"type":"text","remoteDeviceId":"\(studio)","text":"@Desk"}]},
      {"type":"text","text":"by Friday"}
      """)
    reply.replaceText("by Thursday")
    XCTAssertTrue(reply.isSupported)
    guard case .array(let note) = reply.parts.first?["note"] else {
      return XCTFail("Lost the feedback note")
    }
    XCTAssertEqual(note.first?["deviceId"]?.string, studio)
    XCTAssertEqual(reply.text, "by Thursday")
  }

  func testRetakingVoiceNotesLeavesTheOriginalFileAndCaptionIntact() throws {
    let before = try decode(#"{"type":"file","fileId":"doc"},{"type":"text","text":"收据"}"#)
    var revised = before
    revised.appendVoiceClip("first")
    revised.appendVoiceClip("second")
    let message = try JSONDecoder().decode(
      ChatUserMessage.self, from: JSONEncoder().encode(ChatDraftDocument(parts: [revised.parts[0]]))
    )
    XCTAssertEqual(try message.attachments().map(\.id), ["first", "second"])
    XCTAssertTrue(message.transcriptBodyParts.isEmpty)
    revised.removeVoiceClips()
    XCTAssertEqual(revised, before)
  }

  func testSuggestionAndDestinationKeepBothSourcesWithoutReplacingTheDestination() throws {
    let destination = try decode(
      #"{"type":"source","kind":"slack","href":"https://example.invalid/a"},{"type":"text","text":"use my notes"}"#
    )
    let suggestion = try decode(
      #"{"type":"source","kind":"slack","href":"https://example.invalid/b"},{"type":"text","text":"recap"}"#
    )
    let joined = try destination.prependingSuggestion(suggestion)
    XCTAssertEqual(joined.parts.filter { $0["type"]?.string == "source" }, [destination.parts[0]])
    XCTAssertEqual(joined.parts.first?["type"]?.string, "additional_info")
    XCTAssertTrue(joined.text.hasPrefix("recap"))
    XCTAssertTrue(joined.text.hasSuffix("use my notes"))
  }

  func testFuturePartsRemainRecoverableWithoutAuthorizingAnOlderEditor() throws {
    let draft = try decode(#"{"type":"text","text":"memo"},{"type":"future_quote","offset":17}"#)
    XCTAssertFalse(draft.isSupported)
    let persisted = try JSONDecoder().decode(
      ChatDraftDocument.self, from: JSONEncoder().encode(draft))
    XCTAssertEqual(persisted.parts.last?["offset"], .number(17))
    XCTAssertEqual(persisted.text, "memo")
  }

  func testUnicodeReplacementAcrossAReferencePreservesItsDisplayPosition() throws {
    var draft = try decode(
      """
      {"type":"text","text":"🎾 春 "},{"type":"project","projectId":"\(studio)","nameSnapshot":"球赛"},
      {"type":"text","text":" 周日"}
      """)
    draft.replaceText("🎾 夏  周日")
    let result = draft.trimmingWhitespace()
    XCTAssertEqual(result.parts[1]["projectId"]?.string, studio)
    XCTAssertEqual(result.contextLabels, ["球赛"])
    XCTAssertEqual(result.text, "🎾 夏  周日")
  }

  func testAnnotatedAttachmentSharesTheDerivedImageWithoutExposingTheOriginal() throws {
    let json = """
      {"version":1,"parts":[{"type":"file","fileId":"original","filenameSnapshot":"report.v2.jpg",
      "contentType":"image/jpeg","annotatedFileId":"marked"},{"type":"text","text":"see circle"}]}
      """
    let message = try JSONDecoder().decode(ChatUserMessage.self, from: Data(json.utf8))
    let files = try message.attachments()
    XCTAssertEqual(files.map(\.id), ["marked"])
    XCTAssertEqual(files.first?.filename, "report.v2.annotated.png")
    XCTAssertEqual(files.first?.contentType, "image/png")
    XCTAssertEqual(message.displayText, "see circle")
  }

  func testModelAndWorkflowContextStayOutOfACopiedAnswer() throws {
    let message = ChatUserMessage(parts: [
      .init(type: "automation", workflowName: "Weather", automationBrief: "local forecast"),
      .init(type: "model", selectedModel: "gpt-5.6-sol", serviceTier: "priority"),
      .init(type: "text", text: "Tokyo")
    ])
    XCTAssertEqual(message.displayText, "Tokyo")
    XCTAssertEqual(message.annotation?.workflowName, "Weather")
    XCTAssertEqual(message.model?.isFast, true)
    XCTAssertThrowsError(
      try ChatUserMessage(parts: [.init(type: "file", fileId: "x")]).attachments())
  }
}

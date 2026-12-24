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

  func testProjectAndWorkspaceReferencesRoundTripInDraftsAndReadBackInHistory() throws {
    let id = "30000000-0000-4000-8000-000000000001"
    let project = #"{"type":"project","projectId":"\#(id)","nameSnapshot":"Launch"}"#
    let file =
      #"{"type":"workspace_file","workspaceId":"\#(id)","path":"src/App.swift","entryKind":"file"}"#
    let folder =
      #"{"type":"workspace_file","workspaceId":"\#(id)","path":"docs","entryKind":"directory"}"#
    for input in [
      project, file, folder, #"{"type":"feedback","quote":"Here","note":[\#(file),\#(folder)]}"#
    ] {
      let draft = try JSONDecoder().decode(ChatDraftDocument.self, from: data(input))
      XCTAssertTrue(draft.isSupported)
      XCTAssertTrue(draft.hasTextContent)
      let saved = try JSONEncoder().encode(draft.trimmingWhitespace())
      XCTAssertEqual(
        try JSONDecoder().decode(MessageJSON.self, from: saved),
        try JSONDecoder().decode(MessageJSON.self, from: data(input)))
    }
    XCTAssertEqual(
      try transcript("\(project),\(file),\(folder)").messages.first?.text,
      "Launch@src/App.swift@docs")
    let future = file.replacingOccurrences(of: #""file""#, with: #""unknown""#)
    let protected = try JSONDecoder().decode(ChatDraftDocument.self, from: data(future))
    XCTAssertFalse(protected.isSupported)
  }

  func testSkillOnlyMessagesAndQuotedSkillsKeepTheirIdentityAndReadableCommand() throws {
    let id = "30000000-0000-4000-8000-000000000001"
    for scope in ["workspace", "personal"] {
      let skill =
        #"{"type":"workspace_skill","workspaceId":"\#(id)","scope":"\#(scope)","name":"review","path":"skills/review/SKILL.md"}"#
      let text = #"{"type":"text","text":" check this"}"#
      let note = #"{"type":"feedback","quote":"Plan","note":[\#(skill),\#(text)]}"#
      for parts in [skill, "\(skill),\(text)", note] {
        let draft = try JSONDecoder().decode(ChatDraftDocument.self, from: data(parts))
        XCTAssertTrue(draft.isSupported)
        XCTAssertTrue(draft.hasTextContent)
        let saved = try JSONEncoder().encode(draft.trimmingWhitespace())
        XCTAssertEqual(
          try JSONDecoder().decode(MessageJSON.self, from: saved),
          try JSONDecoder().decode(MessageJSON.self, from: data(parts)))
        let message = try JSONDecoder().decode(ChatUserMessage.self, from: saved)
        try message.validate()
        let part = try XCTUnwrap(message.parts.first?.note?.first ?? message.parts.first)
        XCTAssertEqual(part.workspaceId, id)
        XCTAssertEqual(part.scope, scope)
        XCTAssertEqual(part.path, "skills/review/SKILL.md")
        XCTAssertEqual(part.displayText, "/review")
      }
      XCTAssertEqual(try transcript(skill).messages.map(\.text), ["/review"])
      XCTAssertEqual(try transcript("\(skill),\(text)").messages.first?.text, "/review check this")
      XCTAssertTrue(
        try XCTUnwrap(transcript(note).messages.first).text.contains("/review check this"))
    }
  }

  func testDraftStoragePreservesNumbersBeyondDoublePrecision() throws {
    let bytes = data(#"{"type":"future","id":9007199254740993}"#)
    let draft = try JSONDecoder().decode(ChatDraftDocument.self, from: bytes)
    let saved = try JSONEncoder().encode(draft)
    let restored = try JSONDecoder().decode(ChatDraftDocument.self, from: saved)
    XCTAssertEqual(restored.parts.first?["id"], .number(9_007_199_254_740_993))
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

  func testTaggedComputerSpansRestoreWriteFormatInTextAndQuotesWithoutBindingPlainNames() throws {
    let device = "10000000-0000-4000-8000-000000000111"
    let profiles = """
      [{"profileId":"20000000-0000-4000-8000-000000000111","name":"Work"},
       {"profileId":"20000000-0000-4000-8000-000000000222","name":"Work"}]
      """
    let tagged = """
      {"type":"text","text":"@My Mac","remoteDeviceId":"\(device)","chromeProfiles":\(profiles)}
      """
    let expected = """
      {"type":"remote_device","nameSnapshot":"My Mac","deviceId":"\(device)","chromeProfiles":\(profiles)}
      """
    let literal = #"{"type":"text","text":"@My Mac"}"#
    func quote(_ body: String) -> String {
      #"{"type":"feedback","quote":"Run here","note":[\#(body)]}"#
    }
    for (input, output) in [
      (tagged, expected), (quote(tagged), quote(expected)),
      ("\(literal),\(tagged)", "\(literal),\(expected)")
    ] {
      let draft = try JSONDecoder().decode(ChatDraftDocument.self, from: data(input))
      XCTAssertTrue(draft.isSupported)
      XCTAssertTrue(draft.hasTextContent)
      let saved = try JSONEncoder().encode(draft.trimmingWhitespace())
      XCTAssertEqual(
        try JSONDecoder().decode(MessageJSON.self, from: saved),
        try JSONDecoder().decode(MessageJSON.self, from: data(output)))
      XCTAssertEqual(try JSONDecoder().decode(ChatDraftDocument.self, from: saved), draft)
    }
    XCTAssertEqual(try transcript(expected).messages.first?.text, "@My Mac")
    XCTAssertEqual(try transcript(quote(expected)).messages.first?.text, "\nRun here\n@My Mac\n")
  }

  func testIncompleteComputerSpansStayProtectedFromPlainTextEdits() throws {
    let broken = #"{"type":"text","text":"@Mac","remoteDeviceId":"invalid"}"#
    let draft = try JSONDecoder().decode(ChatDraftDocument.self, from: data(broken))
    XCTAssertFalse(draft.isSupported)
    let saved = try JSONEncoder().encode(draft)
    XCTAssertEqual(try JSONDecoder().decode(ChatDraftDocument.self, from: saved), draft)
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

  func testFeedbackKeepsItsSourceWhileCopyExposesOnlyReadableContent() throws {
    let catalog = "40000000-0000-4000-8000-000000000072"
    let request = """
      {"type":"additional_info","text":"Internal brief"},
      {"type":"artifact","artifactId":"\(catalog)","titleSnapshot":"**Notes**"},
      {"type":"feedback","quote":"Budget","source":{"type":"mail","id":"draft-1","status":"sent","sentId":"message-1"},
       "note":[{"type":"artifact","artifactId":"\(catalog)","titleSnapshot":"Saved plan"}]},
      {"type":"feedback","quote":"Timeline","source":{"type":"artifact","fileId":"file-1","filenameSnapshot":"Plan.md","artifactId":"\(catalog)"},"note":[]}
      """
    let saved = try JSONDecoder().decode(ChatDraftDocument.self, from: data(request))
    let reopened = try JSONDecoder().decode(
      ChatDraftDocument.self, from: JSONEncoder().encode(saved))
    XCTAssertEqual(reopened, saved)
    let sent = try XCTUnwrap(transcript(request).messages.first)
    let parts = try XCTUnwrap(sent.userMessage?.bodyParts)
    XCTAssertEqual(parts.map(\.type), ["artifact", "feedback", "feedback"])
    let mail = try XCTUnwrap(parts.first { $0.quote == "Budget" })
    XCTAssertEqual(mail.note?.first?.artifactId, catalog)
    XCTAssertEqual(mail.source, .mail(id: "draft-1", status: .sent, sentId: "message-1"))
    XCTAssertEqual(
      parts.last?.source,
      .artifact(fileId: "file-1", filenameSnapshot: "Plan.md", artifactId: catalog))
    for visible in ["**Notes**", "Budget", "Saved plan", "Timeline"] {
      XCTAssertTrue(sent.copyText.contains(visible))
    }
    for hidden in ["Internal brief", catalog, "file-1", "message-1", "draft-1"] {
      XCTAssertFalse(sent.copyText.contains(hidden))
    }
    XCTAssertTrue(
      try transcript(#"{"type":"additional_info","text":"Internal brief"}"#).messages.isEmpty)
  }

  func testDraftEditsKeepDistinctArtifactIdentitiesAndLeaveTypedLabelsAlone() throws {
    let first =
      #"{"type":"artifact","artifactId":"40000000-0000-4000-8000-000000000071","titleSnapshot":"Plan.pdf"}"#
    let second =
      #"{"type":"artifact","artifactId":"40000000-0000-4000-8000-000000000072","titleSnapshot":"Plan.pdf"}"#
    let label = "[Artifact: Plan.pdf]"
    let decoder = JSONDecoder()
    let only = try decoder.decode(ChatDraftDocument.self, from: data(first))
    XCTAssertTrue(only.isSupported)
    XCTAssertTrue(only.hasTextContent)
    XCTAssertEqual(only.contextLabels, ["Plan.pdf"])

    for other in [second, #"{"type":"feedback","quote":"Compare","note":[\#(second)]}"#] {
      let parts = #"\#(first),{"type":"text","text":"\#(label)"},\#(other)"#
      var draft = try decoder.decode(ChatDraftDocument.self, from: data(parts))
      XCTAssertTrue(draft.isSupported)
      draft.replaceText(label + " edited")
      let saved = try JSONEncoder().encode(draft.trimmingWhitespace())
      let expected = #"\#(first),{"type":"text","text":"\#(label) edited"},\#(other)"#
      XCTAssertEqual(
        try decoder.decode(MessageJSON.self, from: saved),
        try decoder.decode(MessageJSON.self, from: data(expected)))
    }
  }

  func testInvalidKnownReferencesFailInBothMessagesAndNestedNotes() throws {
    let catalog = "40000000-0000-4000-8000-000000000072"
    for invalid in [
      #"{"type":"workspace_skill","workspaceId":"\#(catalog)","name":" ","scope":"personal","path":"x"}"#,
      #"{"type":"workspace_skill","workspaceId":"\#(catalog)","name":"abc","scope":"other","path":"x"}"#,
      #"{"type":"workspace_skill","workspaceId":"\#(catalog)","name":"abc","scope":"workspace"}"#,
      #"{"type":"workspace_skill","workspaceId":"bad","name":"abc","scope":"workspace","path":"x"}"#,
      #"{"type":"artifact","artifactId":"bad","titleSnapshot":"Plan"}"#,
      #"{"type":"artifact","artifactId":"40000000-0000-0000-0000-000000000072","titleSnapshot":"Plan"}"#,
      #"{"type":"artifact","artifactId":"\#(catalog)","titleSnapshot":""}"#,
      #"{"type":"artifact","artifactId":"\#(catalog)","titleSnapshot":"Plan","href":"https://example.invalid"}"#,
      #"{"type":"artifact","titleSnapshot":"Plan"}"#
    ] {
      for parts in [invalid, #"{"type":"feedback","quote":"Plan","note":[\#(invalid)]}"#] {
        XCTAssertThrowsError(try transcript(parts), invalid)
        let draft = try JSONDecoder().decode(ChatDraftDocument.self, from: data(parts))
        XCTAssertFalse(draft.isSupported, invalid)
      }
    }
    for source in [
      #"{"type":"artifact","filenameSnapshot":"Plan.md"}"#,
      #"{"type":"mail","id":"message","status":"future"}"#,
      #"{"type":"mail","id":"","status":"draft"}"#,
      #"{"type":"mail","id":"draft","status":"sent","sentId":""}"#
    ] {
      XCTAssertThrowsError(
        try transcript(#"{"type":"feedback","quote":"Note","note":[],"source":\#(source)}"#), source
      )
    }
  }
}

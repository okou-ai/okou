import ChatDomain
import Foundation
import XCTest

final class ChatUserMessageTests: XCTestCase {
  func testMixedRecordingsExtractIntoVoiceAttachmentsAndLeaveBodyPartsClean() throws {
    let document = try storedMessage(
      """
      {"type":"voice","clips":[{"fileId":"a"},{"fileId":"b"}]},
      {"type":"text","text":" before "},{"type":"template","titleSnapshot":"Slides"},
      {"type":"file","fileId":"a","filenameSnapshot":"Original.m4a","contentType":"audio/mp4"},
      {"type":"voice","clips":[{"fileId":"c"}]},{"type":"text","text":" after"}
      """)
    let message = try XCTUnwrap(history([document]).messages.first)
    let parts = try XCTUnwrap(message.userMessage?.transcriptBodyParts)
    XCTAssertEqual(parts.map(\.type), ["text", "template", "text"])
    XCTAssertEqual(
      message.attachments.filter(\.isVoiceRecording).map(\.id), ["a", "b", "c"])
    XCTAssertEqual(
      message.attachments.filter { !$0.isVoiceRecording }.map(\.filename), ["Original.m4a"])
    XCTAssertEqual(message.copyText, " before Slides after")
  }

  func testVoiceWithoutAuthoredTextLeavesTheQueueOutsideTheBody() throws {
    let voice = #"{"type":"voice","clips":[{"fileId":"b"},{"fileId":"a"}]}"#
    let whitespace = #"{"type":"text","text":" \n "}"#
    let template = #"{"type":"template","titleSnapshot":"Slides"}"#
    let pure = try storedMessage([whitespace, voice].joined(separator: ","))
    let mixed = try storedMessage([voice, template, voice].joined(separator: ","))
    XCTAssertTrue(pure.transcriptBodyParts.isEmpty)
    XCTAssertEqual(mixed.transcriptBodyParts.map(\.displayText), ["Slides"])
    XCTAssertEqual(
      try mixed.attachments().filter(\.isVoiceRecording).map(\.id), ["b", "a", "b", "a"])
  }

  func testHistorySkipsUnknownPartsAndSourcesWithoutLosingMessagesOrAnnotations() throws {
    let document = try storedMessage(
      """
      {"type":"text","text":"Before "},
      {"type":"source","kind":"agent","threadId":"\(identity(21))","titleSnapshot":"Old chat"},
      {"type":"future","text":{"value":1}},
      {"type":"source","kind":"future","source":42},
      {"type":"text","text":"after"},
      {"type":"source","kind":"slack","href":"https://example.slack.com/archives/C1/p1"}
      """)
    let unknownOnly = try storedMessage(#"{"type":"future","text":"Hidden"}"#)
    let forwarded = try storedMessage(
      """
      {"type":"chat_thread","threadId":"\(identity(21))","runId":"\(identity(22))","titleSnapshot":"Current chat"},
      {"type":"text","text":"Next message"}
      """)
    let messages = try history([document, unknownOnly, forwarded]).messages

    XCTAssertEqual(messages.map(\.text), ["Before after", "Next message"])
    XCTAssertEqual(document.parts.map(\.type), ["text", "text", "source"])
    XCTAssertEqual(document.annotation?.kind, "slack")
    XCTAssertEqual(forwarded.annotation?.runId, identity(22))
  }

  func testStoredFeedbackKeepsReadableNotePartsInOrder() throws {
    let document = try storedMessage(
      """
      {"type":"feedback","quote":"A passage","note":[
        {"type":"text","text":"Read "},{"type":"future","text":42},{"type":"file","fileId":false},
        {"type":"template","titleSnapshot":"the note"}
      ]}
      """)
    let message = try XCTUnwrap(history([document]).messages.first)
    XCTAssertEqual(message.text, "\nA passage\nRead the note\n")
  }

  func testFeedbackSourcesPreserveMailAndArtifactIdentityAndFilenameSnapshots() throws {
    let document = try storedMessage(
      #"""
      {"type":"feedback","quote":"No source","note":[]},
      {"type":"feedback","quote":"Draft","note":[],"source":{"type":"mail","id":"mail-draft","status":"draft"}},
      {"type":"feedback","quote":"Sent","note":[],"source":{"type":"mail","id":"mail-sent","status":"sent","sentId":"sent-message"}},
      {"type":"feedback","quote":"First file","note":[],"source":{"type":"artifact","fileId":"file-a","filenameSnapshot":"Original.md","artifactId":"artifact"}},
      {"type":"feedback","quote":"Same name, different file","note":[],"source":{"type":"artifact","fileId":"file-b","filenameSnapshot":"Original.md","artifactId":"artifact"}},
      {"type":"feedback","quote":"Later filename","note":[],"source":{"type":"artifact","fileId":"file-a","filenameSnapshot":"Renamed.md","artifactId":"artifact"}}
      """#)
    let message = try XCTUnwrap(history([document]).messages.first)
    let parts = try XCTUnwrap(message.userMessage?.bodyParts)
    XCTAssertEqual(
      parts.map(\.source),
      [
        nil,
        .mail(id: "mail-draft", status: .draft, sentId: nil),
        .mail(id: "mail-sent", status: .sent, sentId: "sent-message"),
        .artifact(fileId: "file-a", filenameSnapshot: "Original.md", artifactId: "artifact"),
        .artifact(fileId: "file-b", filenameSnapshot: "Original.md", artifactId: "artifact"),
        .artifact(fileId: "file-a", filenameSnapshot: "Renamed.md", artifactId: "artifact")
      ])
    XCTAssertNotEqual(parts[3].source, parts[4].source)
    XCTAssertNotEqual(parts[3].source, parts[5].source)
    XCTAssertTrue(message.copyText.contains("Same name, different file"))
    XCTAssertFalse(message.copyText.contains("mail-draft"))
    XCTAssertFalse(message.copyText.contains("file-a"))
  }

  func testKnownFeedbackSourcesRequireTheirVariantMetadata() throws {
    for source in [
      #"{"type":"artifact","filenameSnapshot":"Notes.md"}"#,
      #"{"type":"artifact","fileId":"file","filenameSnapshot":42}"#,
      #"{"type":"mail","id":"draft","status":"future"}"#,
      #"{"type":"mail","status":"sent"}"#,
      #"{"type":"future","fileId":"file","filenameSnapshot":"Notes.md"}"#
    ] {
      XCTAssertThrowsError(
        try storedMessage(
          "{\"type\":\"feedback\",\"quote\":\"Passage\",\"note\":[],\"source\":\(source)}"), source)
    }
    for source in [
      #"{"type":"artifact","fileId":"","filenameSnapshot":"Notes.md"}"#,
      #"{"type":"artifact","fileId":"file","filenameSnapshot":""}"#,
      #"{"type":"artifact","fileId":"file","filenameSnapshot":"Notes.md","artifactId":""}"#,
      #"{"type":"mail","id":"","status":"draft"}"#,
      #"{"type":"mail","id":"draft","status":"sent","sentId":""}"#
    ] {
      let document = try storedMessage(
        "{\"type\":\"feedback\",\"quote\":\"Passage\",\"note\":[],\"source\":\(source)}")
      XCTAssertThrowsError(try history([document]), source)
    }
  }

  func testMalformedKnownPartsAndDiscriminatorsStillFail() throws {
    for raw in [
      #"{"text":"Missing type"}"#, #"{"type":42}"#, #"{"type":"source"}"#,
      #"{"type":"source","kind":42}"#, #"{"type":"text","text":42}"#,
      #"{"type":"feedback","quote":"A passage","note":[{"type":"text","text":42}]}"#
    ] {
      XCTAssertThrowsError(try storedMessage(raw), raw)
    }
    let missingText = try storedMessage(#"{"type":"text"}"#)
    XCTAssertThrowsError(try history([missingText]))
  }

  func testArtifactReferencesKeepCatalogIdentityAndLiteralTitlesInHistoryAndFeedback() throws {
    let artifact = identity(72)
    let document = try storedMessage(
      """
      {"type":"text","text":"Review "},
      {"type":"artifact","artifactId":"\(artifact)","titleSnapshot":"Original **plan**"},
      {"type":"future","titleSnapshot":{"value":1}},
      {"type":"feedback","quote":"Check this","note":[
        {"type":"text","text":"Compare "},
        {"type":"artifact","artifactId":"\(artifact)","titleSnapshot":"Saved plan"}
      ]}
      """)
    let standalone = try storedMessage(
      """
      {"type":"artifact","artifactId":"\(artifact)","titleSnapshot":"https://example.invalid/plan"}
      """)
    let messages = try history([document, standalone]).messages
    XCTAssertEqual(
      messages.map(\.copyText),
      [
        "Review Original **plan**\nCheck this\nCompare Saved plan\n",
        "https://example.invalid/plan"
      ])
    XCTAssertEqual(document.bodyParts.map(\.type), ["text", "artifact", "feedback"])
    XCTAssertEqual(document.bodyParts[1].artifactId, artifact)
    XCTAssertEqual(document.bodyParts[2].note?.last?.artifactId, artifact)
    XCTAssertEqual(messages[1].userMessage?.transcriptBodyParts.first?.artifactId, artifact)
  }

  func testArtifactOnlyHistoryPreservesNonemptyTitlesAndCatalogUuidForms() throws {
    for artifact in [
      identity(72), "40000000-0000-7000-A000-000000000072",
      "00000000-0000-0000-0000-000000000000", "ffffffff-ffff-ffff-ffff-ffffffffffff"
    ] {
      let document = try storedMessage(
        """
        {"type":"artifact","artifactId":"\(artifact)","titleSnapshot":" "}
        """)
      let message = try XCTUnwrap(history([document]).messages.first)
      XCTAssertEqual(message.copyText, " ")
      XCTAssertEqual(message.userMessage?.transcriptBodyParts.first?.artifactId, artifact)
    }
  }

  func testArtifactReferencesRequireTheStrictCatalogMentionShape() throws {
    for part in [
      #"{"type":"artifact","artifactId":"not-a-uuid","titleSnapshot":"Plan"}"#,
      #"{"type":"artifact","artifactId":"40000000-0000-4000-1000-000000000072","titleSnapshot":"Plan"}"#,
      #"{"type":"artifact","artifactId":"40000000-0000-4000-8000-000000000072","titleSnapshot":""}"#,
      #"{"type":"artifact","artifactId":"40000000-0000-4000-8000-000000000072","titleSnapshot":42}"#,
      #"{"type":"artifact","titleSnapshot":"Plan"}"#,
      #"{"type":"artifact","artifactId":"40000000-0000-4000-8000-000000000072","titleSnapshot":"Plan","href":"https://example.invalid"}"#
    ] {
      XCTAssertThrowsError(try history([storedMessage(part)]), part)
      XCTAssertThrowsError(
        try history([storedMessage("{\"type\":\"feedback\",\"quote\":\"Plan\",\"note\":[\(part)]}")]
        ),
        part)
    }
  }

  func testProjectReferencesKeepTheirSavedNameAndIdentityInHistory() throws {
    let project = identity(71)
    let document = try JSONDecoder().decode(
      ChatUserMessage.self,
      from: Data(
        """
        {"version":1,"parts":[{"type":"text","text":"Review "},{"type":"project","projectId":"\(project)","nameSnapshot":"Original launch"},{"type":"feedback","quote":"Check this","note":[{"type":"project","projectId":"\(project)","nameSnapshot":"Original launch"}]}]}
        """.utf8))
    let message = try XCTUnwrap(history([document]).messages.first)
    XCTAssertTrue(message.text.contains("Review Original launch"))
    XCTAssertEqual(message.userMessage?.parts[1].projectId, project)
    XCTAssertEqual(message.userMessage?.parts[1].nameSnapshot, "Original launch")
    try document.validate()
  }

  func testVisiblePartsKeepTheirInlineOrderAndSnapshotsWithoutPrivateContext() throws {
    let document = ChatUserMessage(parts: [
      .init(type: "text", text: "Ask "),
      .init(type: "project", nameSnapshot: "Release Scout", projectId: identity(20)),
      .init(type: "text", text: " about "),
      .init(type: "chat_thread", titleSnapshot: "The release", threadId: identity(21)),
      .init(type: "text", text: " using "),
      .init(type: "template", titleSnapshot: "Original style"),
      .init(type: "additional_info", text: "Private machine context"),
      .init(type: "source", kind: "slack", href: "https://example.slack.com/archives/C1/p1"),
      .init(type: "model", selectedModel: "model-a")
    ])
    let message = try XCTUnwrap(history([document]).messages.first)
    XCTAssertEqual(message.text, "Ask Release Scout about The release using Original style")
    XCTAssertEqual(message.userMessage, document)
    XCTAssertEqual(message.userMessage?.annotation?.kind, "slack")
    XCTAssertEqual(message.userMessage?.bodyParts.count, 6)
    XCTAssertFalse(message.text.contains("Private machine context"))
  }

  func testSourceOnlyMessagesAndAutomationBriefsRemainVisible() throws {
    let source = ChatUserMessage(parts: [.init(type: "source", kind: "mcp", clientName: "Research")]
    )
    let automation = ChatUserMessage(parts: [
      .init(
        type: "automation", workflowName: "Morning brief", workflowId: identity(30),
        automationBrief: "  A new matching email arrived.  ")
    ])
    let result = try history([source, automation])
    XCTAssertEqual(result.messages.count, 2)
    XCTAssertEqual(result.messages[0].text, "")
    XCTAssertEqual(result.messages[0].userMessage?.annotation?.clientName, "Research")
    XCTAssertEqual(result.messages[1].text, "A new matching email arrived.")
    XCTAssertEqual(result.messages[1].userMessage?.annotation?.workflowId, identity(30))
    XCTAssertEqual(result.messages[1].userMessage?.annotation?.workflowName, "Morning brief")
  }

  func testExplicitAutomationBodyTakesPrecedenceOverTheTriggerBrief() throws {
    let document = ChatUserMessage(parts: [
      .init(type: "text", text: "Review the release"),
      .init(type: "automation", workflowName: "Nightly review", automationBrief: "Trigger context")
    ])
    XCTAssertEqual(try history([document]).messages.first?.text, "Review the release")
  }

  func testFeedbackAndTemplateOnlyMessagesAreNotDropped() throws {
    let quote = ChatUserMessage(parts: [
      .init(
        type: "feedback", quote: "The selected passage",
        note: [
          .init(type: "text", text: "Compare with "),
          .init(type: "chat_thread", titleSnapshot: "Earlier plan", threadId: identity(32))
        ])
    ])
    let template = ChatUserMessage(parts: [.init(type: "template", titleSnapshot: "Editorial")])
    let messages = try history([quote, template]).messages
    XCTAssertEqual(messages.count, 2)
    XCTAssertTrue(messages[0].text.contains("The selected passage"))
    XCTAssertTrue(messages[0].text.contains("Compare with Earlier plan"))
    XCTAssertEqual(messages[0].userMessage?.bodyParts.first?.note?.last?.threadId, identity(32))
    XCTAssertEqual(messages[1].text, "Editorial")
  }

  func testHiddenContextAloneDoesNotProduceAUserBubble() throws {
    let document = ChatUserMessage(parts: [
      .init(type: "additional_info", text: "Private context"),
      .init(type: "model", selectedModel: "model-a")
    ])
    XCTAssertTrue(try history([document]).messages.isEmpty)
  }

  func testAnnotatedFilesKeepTheOriginalIdentityAndUseTheRenderedDerivative() throws {
    let document = ChatUserMessage(parts: [
      .init(
        type: "file", fileId: "original-file", contentType: "image/jpeg",
        filenameSnapshot: "marked-photo.jpg", annotatedFileId: "annotated-file")
    ])
    let attachment = try XCTUnwrap(history([document]).messages.first?.attachments.first)
    XCTAssertEqual(attachment.id, "original-file")
    XCTAssertEqual(attachment.downloadID, "annotated-file")
    XCTAssertEqual(attachment.contentType, "image/png")
    XCTAssertEqual(attachment.filename, "marked-photo.jpg")
  }

  func testModelAndFastModeChangesFollowNewRunBoundaries() throws {
    func row(_ index: Int, model: String, tier: String? = nil, run: Int) -> ChatEvent {
      ChatEvent(
        id: identity(index), runId: identity(run), createdAt: .now, eventType: .inputPrompt,
        payload: .init(
          userMessage: .init(parts: [
            .init(type: "text", text: "Message \(index)"),
            .init(type: "model", selectedModel: model, serviceTier: tier)
          ])))
    }
    let messages = try ChatEventProjection.history(
      rows: [
        row(1, model: "model-a", run: 10),
        row(2, model: "model-b", run: 10),
        row(3, model: "model-a", tier: "priority", run: 11),
        row(4, model: "model-b", tier: "priority", run: 12),
        row(5, model: "model-b", tier: "ultrafast", run: 13)
      ], recovering: false
    ).messages
    XCTAssertNil(messages[0].modelChange)
    XCTAssertNil(messages[1].modelChange)
    XCTAssertEqual(messages[2].modelChange, .fastMode(true))
    guard case .model(let changed) = messages[3].modelChange else {
      return XCTFail("A new run must expose its model change")
    }
    XCTAssertEqual(changed.id, "model-b")
    XCTAssertTrue(changed.isFast)
    XCTAssertEqual(messages[4].modelChange, .fastMode(false))
  }

  func testRejectedInputKeepsItsDocumentAndSeparatesItsError() throws {
    let document = ChatUserMessage(parts: [.init(type: "template", titleSnapshot: "The template")])
    let result = try ChatEventProjection.history(
      rows: [
        .init(
          id: identity(1), createdAt: .now, eventType: .inputRejected,
          payload: .init(userMessage: document), inputError: "Unavailable")
      ], recovering: false)
    let message = try XCTUnwrap(result.messages.first)
    XCTAssertEqual(message.userMessage, document)
    XCTAssertEqual(message.inputError, "Unavailable")
    XCTAssertTrue(message.isError)
  }

  func testCapturedAutoAliasesDoNotIntroduceAnExtraModelChange() throws {
    let documents = ["auto", "okou-1.0", "auto"].map { id in
      ChatUserMessage(parts: [
        .init(type: "text", text: "Continue"), .init(type: "model", selectedModel: id)
      ])
    }
    XCTAssertTrue(try history(documents).messages.allSatisfy { $0.modelChange == nil })
  }

  private func history(_ documents: [ChatUserMessage]) throws -> ChatHistory {
    try ChatEventProjection.history(
      rows: documents.enumerated().map { index, document in
        ChatEvent(
          id: identity(index + 1), createdAt: .now, eventType: .inputPrompt,
          payload: .init(userMessage: document))
      }, recovering: false)
  }

  private func storedMessage(_ parts: String) throws -> ChatUserMessage {
    try JSONDecoder().decode(
      ChatUserMessage.self, from: Data("{\"version\":1,\"parts\":[\(parts)]}".utf8))
  }

  private func identity(_ index: Int) -> String {
    String(format: "40000000-0000-4000-8000-%012d", index)
  }
}

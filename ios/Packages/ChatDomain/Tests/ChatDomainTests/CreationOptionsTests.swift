import ChatDomain
import XCTest

final class CreationOptionsTests: XCTestCase {
  private func text(_ value: String) -> MessageJSON {
    .object(["type": .string("text"), "text": .string(value)])
  }

  private func template(_ name: String) -> MessageJSON {
    .object(["type": .string("template"), "titleSnapshot": .string(name)])
  }

  private func context(
    _ options: ChatCreationOptions, file: StaticString = #filePath, line: UInt = #line
  ) throws -> String {
    let draft = ChatDraftDocument(parts: [text("Q3 results")])
    let sent = try XCTUnwrap(options.attaching(to: draft), file: file, line: line)
    XCTAssertEqual(sent.parts.first, draft.parts.first, file: file, line: line)
    XCTAssertEqual(sent.parts.count, 2, file: file, line: line)
    XCTAssertEqual(sent.parts.last?["type"], .string("additional_info"), file: file, line: line)
    return try XCTUnwrap(sent.parts.last?["text"]?.string, file: file, line: line)
  }

  func testDeckContextNamesTheSlideCountInTheWebsWords() throws {
    var options = ChatCreationOptions(mode: .presentation)
    XCTAssertEqual(
      try context(options),
      """
      Presentation mode: produce new content as a presentation; handle questions and revision requests as asked.
      Slide count: Auto (choose the number of slides based on the content)
      """)
    options.choose(length: .standard)
    XCTAssertTrue(try context(options).hasSuffix("\nSlide count: 8-12"))
  }

  func testImageContextNamesTheExactSizeAndPlacement() throws {
    var options = ChatCreationOptions(mode: .image)
    XCTAssertEqual(try context(options), "Create an image.")
    let instagram = try XCTUnwrap(ChatImageSize.platforms.first)
    options.choose(imageSize: try XCTUnwrap(instagram.sizes.first { $0.placement == .storyReel }))
    XCTAssertTrue(
      try context(options).hasPrefix(
        "Create an image.\n\nUser-selected output size: 1080x1920 px (Instagram story reel). "))
  }

  func testSwitchingTasksDropsTheOtherTasksSettings() throws {
    var options = ChatCreationOptions(mode: .presentation)
    options.choose(length: .long)
    options.choose(.presentation)
    XCTAssertEqual(options.length, .long)
    options.choose(.image)
    options.choose(length: .long)
    XCTAssertNil(options.length)
    options.choose(imageSize: ChatImageSize.platforms.first?.sizes.first)
    options.choose(nil)
    XCTAssertEqual(options, ChatCreationOptions())
  }

  func testATaskAloneIsNotAMessage() {
    let options = ChatCreationOptions(mode: .website)
    XCTAssertNil(options.attaching(to: nil))
    XCTAssertEqual(options.attaching(to: ChatDraftDocument()), ChatDraftDocument())
  }

  func testTheDraftKeepsOneTemplateAheadOfItsText() {
    let quote = MessageJSON.object([
      "type": .string("feedback"), "quote": .string("Revenue grew"),
      "note": .array([template("Old"), text("Say more")])
    ])
    var draft = ChatDraftDocument(parts: [text("Use "), template("Older"), text("here"), quote])
    XCTAssertEqual(draft.templates, [template("Older"), template("Old")])

    draft.replaceTemplates(with: template("New"))
    XCTAssertEqual(draft.templates, [template("New")])
    XCTAssertEqual(draft.parts.first, template("New"))
    XCTAssertEqual(draft.text, "Use here")
    XCTAssertEqual(draft.parts.last?["note"], .array([text("Say more")]))

    draft.replaceTemplates(with: nil)
    XCTAssertTrue(draft.templates.isEmpty)
    XCTAssertEqual(draft.text, "Use here")
  }

  func testASentTemplateLeavesTheSentenceOnlyWhenItLeads() throws {
    func message(_ parts: String) throws -> ChatUserMessage {
      try JSONDecoder().decode(
        ChatUserMessage.self, from: Data(#"{"version":1,"parts":[\#(parts)]}"#.utf8))
    }
    let deck =
      #"{"type":"template","titleSnapshot":"Chalkboard","template":{"type":"presentation","selection":{"templateId":"chalk"}}}"#
    let led = try message(#"\#(deck),{"type":"text","text":"Q3 results"}"#)
    XCTAssertEqual(led.transcriptBodyParts.map(\.type), ["text"])
    XCTAssertEqual(led.displayText, "Q3 results")
    XCTAssertEqual(
      led.leadingTemplates.first?.templateReference?["template"]?["selection"]?["templateId"],
      .string("chalk"))

    let inline = try message(#"{"type":"text","text":"Like "},\#(deck)"#)
    XCTAssertTrue(inline.leadingTemplates.isEmpty)
    XCTAssertEqual(inline.displayText, "Like Chalkboard")

    let alone = try message(deck)
    XCTAssertTrue(alone.transcriptBodyParts.isEmpty)
    XCTAssertEqual(alone.displayText, "Chalkboard")
  }
}

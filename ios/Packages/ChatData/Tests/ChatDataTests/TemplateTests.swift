import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@MainActor
final class TemplateTests: XCTestCase {
  func testTemplateOnlyReplyKeepsTheSelectedFormatAndColor() async throws {
    let catalog = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/builtin-templates")
      return .presentationCatalog
    }
    let items = try await catalog.commands.builtinTemplates()
    let deck = try XCTUnwrap(items.first)
    XCTAssertEqual(deck.themes.first?.id, "ocean")
    XCTAssertNil(deck.reference(format: .pptx))
    XCTAssertNil(deck.reference(themeID: "unknown"))
    let part = try XCTUnwrap(deck.reference(format: .html, themeID: "desert"))
    let other = try XCTUnwrap(deck.reference(format: .html, themeID: "ocean"))
    XCTAssertTrue(deck.matches(part))
    XCTAssertEqual(deck.selectedTheme(for: part)?.cover.absoluteString, "https://example.invalid/y")
    XCTAssertEqual(
      deck.selectedTheme(for: other)?.cover.absoluteString, "https://example.invalid/a")
    XCTAssertFalse(deck.matches(.object(["type": .string("text")])))
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("POST", "/api/chat/events")
      return try .init(status: 201, json: ["threadId": fixtureThread])
    }
    _ = try await api.commands.send(
      threadID: fixtureThread, text: "", attachments: [], document: ChatDraftDocument(parts: [part])
    )
    let request = try trace.single().fields()
    XCTAssertEqual(request["hasTextContent"], .bool(true))
    XCTAssertEqual(request["userMessage"]?["parts"], .array([part]))
    XCTAssertEqual(part["template"]?["selection"]?["colorSystemId"], .string("color-system:desert"))
    XCTAssertEqual(part["template"]?["selection"]?["outputFormat"], .string("html"))
  }

  func testWorkspaceTemplateKeepsOnlyItsStableIdentityInTheDraft() async throws {
    let api = ChatHTTPFixture.api { req in
      try req.require("GET", "/api/user-templates")
      return .init(
        body: """
          [{"id":"\(fixtureThread)","kind":"document","title":"Letter","sourceFilename":"Letter.docx",
            "ownerUserId":"user_alex","ownerDisplayName":"Alex","visibility":"organization",
            "canManage":false,"coverUrl":"https://example.invalid/private-cover",
            "coverHasMorePages":false,"pageCount":null,"previewAssets":[],
            "createdAt":"2026-12-01T10:00:00Z","updatedAt":"2026-12-01T10:00:00Z"}]
          """)
    }
    let templates = try await api.commands.workspaceTemplates()
    let item = try XCTUnwrap(templates.first)
    XCTAssertEqual(item.owner, "Alex")
    let reference = try XCTUnwrap(item.reference())
    XCTAssertTrue(item.matches(reference))
    XCTAssertEqual(
      reference,
      .object([
        "type": .string("template"), "titleSnapshot": .string("Letter"),
        "template": .object([
          "type": .string("custom"),
          "selection": .object(["userTemplateId": .string(fixtureThread)])
        ])
      ]))
  }
}

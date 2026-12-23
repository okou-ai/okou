import ChatData
import Foundation
import XCTest

@testable import Okou

@MainActor
final class GmailAttachmentRenderingTests: XCTestCase {
  func testOnlyCompleteAssistantCardsPromoteAndKeepTheirWireURL() async throws {
    let origin = try XCTUnwrap(URL(string: "https://app.okou.ai"))
    let cache = MessageMarkdownCache(baseURL: origin)
    defer { cache.clear() }
    let thread = "cbd331ef-5ecf-4623-994c-53bf22525557"
    let event = "42618d4d-105b-44ce-a9da-ab89ef5365ea"
    let url =
      "/chats/\(thread)#gmail-attachment?connectionId=09d4951b-a326-4db6-8e2c-a749a1d88829"
      + "&messageId=ab123&from=a%40example.org&file=a%20b.pdf"
    for source in [url, "[Review](\(url))", "Before\n\n[Review](https://app.okou.ai\(url))"] {
      let request = try XCTUnwrap(
        ChatGmailAttachmentRequest(source: source, threadID: thread, eventID: event))
      let content = await cache.content(for: source)
      let card = MessageActionBody.Block.gmailAttachment(request)
      XCTAssertTrue(
        MessageActionBody.blocks(
          content, webURL: origin, threadID: thread, permissionMember: nil,
          gmailAttachment: request
        ).contains(card))
      XCTAssertFalse(
        MessageActionBody.blocks(
          content, webURL: origin, threadID: thread, permissionMember: nil
        ).contains(card))
      XCTAssertFalse(
        MessageActionBody.blocks(
          content, webURL: origin, threadID: thread, permissionMember: nil,
          isStreaming: true, gmailAttachment: request
        ).contains(card))
    }
    let fence = String(repeating: "\u{60}", count: 3)
    let source = "\(fence)\n\(url)\n\(fence)"
    let request = try XCTUnwrap(
      ChatGmailAttachmentRequest(source: source, threadID: thread, eventID: event))
    let blocks = MessageActionBody.blocks(
      await cache.content(for: source), webURL: origin, threadID: thread, permissionMember: nil,
      gmailAttachment: request)
    XCTAssertFalse(blocks.contains(.gmailAttachment(request)))
  }
}

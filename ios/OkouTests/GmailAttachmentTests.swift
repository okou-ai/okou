import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

private typealias GmailFixtures = ConnectorHTTPFixtures
private let threadID = GmailFixtures.threadID
private let eventID = "a8d20698-45ba-44f3-b626-231c5d1f4677"
private let url =
  "/chats/\(threadID)#gmail-attachment?connectionId=\(GmailFixtures.siblingID)"
  + "&messageId=abc01&from=a%2Bb%40example.org&file=a+b.pdf&file=%E5%9B%BE%2B.png"

final class GmailAttachmentTests: XCTestCase {
  private func card() throws -> ChatGmailAttachmentRequest {
    try XCTUnwrap(
      ChatGmailAttachmentRequest(
        source: "Request\n\n[Review](\(url))", threadID: threadID, eventID: eventID))
  }

  func testOriginalLinkAndOnlySafeUniqueFilesFromOneMessage() throws {
    let request = try card()
    XCTAssertEqual(request.sourceURL, url)
    XCTAssertEqual(request.filenames, ["a b.pdf", "图+.png"])
    XCTAssertEqual(request.sender, "a+b@example.org")
    for source in [
      "https://foreign.invalid\(url)", url.replacingOccurrences(of: threadID, with: eventID),
      "\(url)\n\(url)", "inline \(url)", "\(url)&file=a%20b.pdf", "\(url)&file=%E2%80%AEtxt",
      "\(url)&file=..%2Fsecret", "\(url)&file=%00", "\(url)&from=other@example.org",
      "\(url)&messageId=abc", "\(url)&extra=x", "\(url)&file=%ZZ", "\(url)&file=",
      url.replacingOccurrences(
        of: GmailFixtures.siblingID, with: "12345678-1234-0000-1234-123456789012"),
      "\(url)&file=" + String(repeating: "x", count: 256),
      url + (1...9).map { "&file=\($0)" }.joined()
    ] {
      XCTAssertNil(ChatGmailAttachmentRequest(source: source, threadID: threadID, eventID: eventID))
    }
  }
}

import ChatDomain
import Foundation
import XCTest

@testable import Okou

@MainActor
final class UserMessageArtifactMentionTests: XCTestCase {
  func testArtifactTitlesRenderLiterallyWithoutNavigationWhileTextLinksStayActive() throws {
    let document = try JSONDecoder().decode(
      ChatUserMessage.self,
      from: Data(
        #"""
        {"version":1,"parts":[
          {"type":"text","text":"See https://example.invalid/source then "},
          {"type":"artifact","artifactId":"40000000-0000-4000-8000-000000000072","titleSnapshot":"**Plan** https://example.invalid/title"}
        ]}
        """#.utf8))
    try document.validate()
    let content = UserMessageInlineText(
      parts: document.transcriptBodyParts,
      webURL: try XCTUnwrap(URL(string: "https://app.example.invalid"))
    ).content
    XCTAssertEqual(
      String(content.characters),
      "See https://example.invalid/source then **Plan** https://example.invalid/title")
    XCTAssertEqual(
      content.runs.compactMap(\.link),
      [try XCTUnwrap(URL(string: "https://example.invalid/source"))])
  }
}

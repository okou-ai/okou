import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

final class ChatSearchTests: XCTestCase, @unchecked Sendable {
  func testWorkspaceSearchUsesCanonicalQueryAndUTF16SnippetAroundHit() async throws {
    let content =
      String(repeating: "before ", count: 30) + "🪷needle" + String(repeating: " after", count: 30)
    let result = try await search("needle", in: content)
    XCTAssertEqual(result.id, "thread:21")
    let excerpt = result.snippet
    let snippet = String(excerpt.characters)
    XCTAssertTrue(snippet.contains("🪷needle"))
    XCTAssertLessThan(snippet.count, content.count)
    XCTAssertFalse(snippet.contains("�"))
    XCTAssertEqual(highlights(excerpt), ["needle"])
  }

  func testWorkflowSearchShowsTheSavedTitleAndStepsInsteadOfTheDiagramAndIDs() async throws {
    let source = """
      ```workflow-recap
      {"version":1,"workflowId":"b0000000-0000-4000-a000-000000000801","name":"daily","displayName":"🗞️ 晨间简报","recap":{"steps":[{"title":" Fetch changes ","description":"汇总简报"}],"outputs":[],"mermaid":"flowchart LR; A-->B"}}
      ```
      """
    let result = try await search("简报", in: source)
    XCTAssertEqual(result.matchedMessage.content, source)
    XCTAssertEqual(String(result.snippet.characters), "… 🗞️ 晨间简报 daily Fetch changes 汇总简报 …")
    XCTAssertEqual(highlights(result.snippet), ["简报", "简报"])

    let emoji = try await search("🗞️", in: source)
    XCTAssertEqual(highlights(emoji.snippet), ["🗞️"])

    let padded = try await search("简报", in: source + "\r\n ")
    XCTAssertEqual(String(padded.snippet.characters), String(result.snippet.characters))
    XCTAssertEqual(highlights(padded.snippet), ["简报", "简报"])

    let hidden = try await search("flowchart", in: source)
    XCTAssertEqual(String(hidden.snippet.characters), String(result.snippet.characters))
    XCTAssertTrue(highlights(hidden.snippet).isEmpty)
  }

  func testOptionsSearchHighlightsTheLabelAndFollowingProseButNotHiddenMatches() async throws {
    let source = #"""
      Pick one
      ```okou-options
      {"title":"📋 \"Brief\"","options":[{"id":"Brief","label":
      "Brief","preview":"Draft"},{"id":"two","label":"Long","preview":"Brief"}],"actions":[{"type":"confirm","label":"Use it"}],"note":"Next"}
      ```
      Brief summary
      """#.replacingOccurrences(of: "\n", with: "\r\n")
    let result = try await search("Brief", in: source)
    XCTAssertEqual(
      String(result.snippet.characters),
      "… Pick one\r\n📋 \"Brief\" Brief Long Next\r\nBrief summary …")
    XCTAssertEqual(highlights(result.snippet), ["Brief", "Brief", "Brief"])
  }

  func testSearchPreservesLiteralCodeAndUserExamples() async throws {
    let body = """
      {"title":"Demo","options":[{"id":"a","label":"A","preview":"X"}],"actions":[{"type":"confirm","label":"OK"}]}
      """
    let card = "```okou-options\n\(body)\n```"
    for (role, source) in [
      ("user", card), ("assistant", "```json\n\(body)\n```"),
      ("assistant", "```okou-options\n{\"title\":\"Demo\"}\n```"),
      ("assistant", "```okou-options\n\(body)"),
      ("assistant", "````\n\(card)\n````")
    ] {
      let result = try await search("Demo", in: source, role: role)
      XCTAssertEqual(String(result.snippet.characters), "… \(source) …")
      XCTAssertEqual(highlights(result.snippet), ["Demo"])
    }
  }

  func testSearchAuthorizationFailureIsNotAnEmptyResult() async throws {
    let fixture = ChatHTTPFixture.api { request in
      if matchesChatRequest(
        request, method: "GET", path: "/api/chat/search", query: ["keyword": "empty"])
      {
        return ChatHTTPResponse(body: #"{"results":[]}"#)
      }
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/chat/search", query: ["keyword": "private"])
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(status: 403, errorCode: "FORBIDDEN", message: "Forbidden")
    }
    let sync = ChatSync(client: fixture.client)
    let empty = try await sync.searchMessages(keyword: "empty")
    XCTAssertTrue(empty.isEmpty)
    do {
      _ = try await sync.searchMessages(keyword: "private")
      XCTFail("A denied search must remain an error")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 403)
    }
  }

  private func highlights(_ snippet: AttributedString) -> [String] {
    snippet.runs.filter { $0.inlinePresentationIntent == .stronglyEmphasized }
      .map { String(snippet[$0.range].characters) }
  }

  private func search(_ keyword: String, in content: String, role: String = "assistant")
    async throws
    -> ChatSearchResult
  {
    let encoded = try JSONEncoder().encodeString(content)
    let hits = try JSONEncoder().encodeString(
      content.ranges(of: keyword).map {
        let range = NSRange($0, in: content)
        return ["start": range.location, "end": NSMaxRange(range)]
      })
    let fixture = ChatHTTPFixture.api { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/chat/search", query: ["keyword": keyword])
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        body: """
          {"results":[{"chatThreadId":"thread","matchedMessage":{"chatThreadId":"thread","role":"\(role)","content":\(encoded),"createdAt":"2026-10-19T12:00:00Z","seqId":21,"runId":null},"matchedRanges":\(hits)}]}
          """)
    }
    let results = try await ChatSync(client: fixture.client).searchMessages(keyword: keyword)
    return try XCTUnwrap(results.first)
  }
}

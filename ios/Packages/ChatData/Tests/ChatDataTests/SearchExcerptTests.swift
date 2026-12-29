import ChatData
import ChatDataTestSupport
import Foundation
import XCTest

@MainActor
final class SearchExcerptTests: XCTestCase {
  private func search(_ keyword: String, in source: String) async throws -> ChatSearchResult {
    let content = try JSONEncoder().encodeString(source)
    let matches = source.ranges(of: keyword).map { range in
      let span = NSRange(range, in: source)
      return ["start": span.location, "end": NSMaxRange(span)]
    }
    let ranges = try JSONEncoder().encodeString(matches)
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/chat/search", query: ["keyword": keyword])
      return ChatHTTPResponse(
        body: """
          {"results":[{"chatThreadId":"\(fixtureThread)",
            "matchedMessage":{"chatThreadId":"\(fixtureThread)","role":"assistant",
              "content":\(content),"createdAt":"\(fixtureDate)","seqId":52,"runId":"\(fixtureRun)"},
            "matchedRanges":\(ranges)}]}
          """)
    }
    let results = try await ChatSync(client: api.client).searchMessages(keyword: keyword)
    return try XCTUnwrap(results.first)
  }

  private func highlights(_ result: ChatSearchResult) -> [String] {
    let snippet = result.snippet
    return snippet.runs.compactMap { run in
      guard run.inlinePresentationIntent == .stronglyEmphasized else { return nil }
      return String(snippet.characters[run.range])
    }
  }

  func testHiddenPreviewHitKeepsNavigationAndReadableContext() async throws {
    let source = "```html-preview\n<p hidden>Draft</p><p>Roadmap</p>\n```"
    let hidden = try await search("Draft", in: source)
    XCTAssertEqual(String(hidden.snippet.characters), "… Roadmap …")
    XCTAssertEqual(highlights(hidden), [])
    XCTAssertEqual(hidden.matchedMessage.content, source)
    XCTAssertEqual(
      hidden.matchedRanges.first?.start, (source as NSString).range(of: "Draft").location)
    XCTAssertEqual(hidden.id, "\(fixtureThread):52")

    let visible = try await search("Roadmap", in: source)
    XCTAssertEqual(String(visible.snippet.characters), "… Roadmap …")
    XCTAssertEqual(highlights(visible), ["Roadmap"])
  }

  func testOnlyVisibleOccurrencesSurviveMarkupEntitiesAndWhitespace() async throws {
    let source = """
      ~~~html-preview
      <style>.draft { display: none }</style><p class="draft">Sales</p>
      <script>report("Sales")</script><!-- Sales -->
      <p title="Sales > 0">📈 Q1 &amp;    Q2 &mdash; <b>Sales</b></p>
      <div style="visibility:hidden"><span>Sales</span></div>
      ~~~
      """
    let result = try await search("Sales", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… 📈 Q1 & Q2 — Sales …")
    XCTAssertEqual(highlights(result), ["Sales"])
  }

  func testOnlyActiveStylesAffectPreviewTextEvenAfterTheMatch() async throws {
    let source = """
      ~~~html-preview
      <!-- <style>p { display:none }</style> -->
      <script>const example = "<style>p {display:none}</style>"</script>
      <div class="draft">Sales</div><p id="total">📈 Sales</p>
      <style media="print">p { display:none }</style>
      <style>
        /* internal */ .draft { display: none }
        #total { /* display:none */ visibility:visible }
        p { visibility:hidden }
        @media print { p { display:none } }
      </style>
      ~~~
      """
    let result = try await search("Sales", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… 📈 Sales …")
    XCTAssertEqual(highlights(result), ["Sales"])
  }

  func testQuotedPreviewPreservesComparisonsAndOnlyTheVisibleMatch() async throws {
    let source = [
      ">> ~~~html-preview", ">> <style>", ">> .draft { display:none }", ">> </style>",
      ">> <p class='draft'>收入</p>", ">> <p>📈 收入 > 100</p>", ">> ~~~"
    ].joined(separator: "\r\n")
    let result = try await search("收入", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… 📈 收入 > 100 …")
    XCTAssertEqual(highlights(result), ["收入"])
  }

  func testDisplayRemovesDescendantsButVisibilityCanBeRestored() async throws {
    let source = """
      ~~~html-preview
      <style>
        .draft { display:none !important }
        .private { visibility:hidden }
        .published { visibility:visible }
      </style>
      <div class="draft" style="display:block"><span style="visibility:visible">Sales</span></div>
      <p class="private">Sales <b style="visibility:visible">Final Sales</b></p>
      <p class="published private" style="display:none;display:block">Report</p>
      ~~~
      """
    let result = try await search("Sales", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… Final Sales Report …")
    XCTAssertEqual(highlights(result), ["Sales"])
  }

  func testOnlyVisibleSVGLabelsAreHighlighted() async throws {
    let source = """
      ~~~html-preview
      <svg>
        <mask id="mask"><text>Sales</text></mask>
        <g display="none"><text>Sales</text></g>
        <text visibility="hidden">Sales</text>
        <path id="Sales" style="display:none" d="M0,0 L1,1"/><text>Sales</text>
      </svg>
      ~~~
      """
    let result = try await search("Sales", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… Sales …")
    XCTAssertEqual(highlights(result), ["Sales"])
  }

  func testChartLabelsFollowLocalReferencesAndKeepTheirOriginalMatches() async throws {
    let source = """
      ~~~html-preview
      <svg>
        <text>Q4</text><use href="#amount"/><use href="#amount" display="none"/>
        <defs><text id="amount">Sales</text><text id="unused">Draft</text></defs>
        <text>Q1</text><use xlink:href="#amount"/>
      </svg>
      <svg><defs><text id="amount">Draft</text></defs></svg>
      ~~~
      """
    let result = try await search("Sales", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… Q4 Sales Q1 Sales …")
    XCTAssertEqual(highlights(result), ["Sales", "Sales"])
    XCTAssertEqual(result.matchedRanges.count, 1)
  }

  func testChartReferenceCycleDoesNotLoseFollowingText() async throws {
    let source = """
      ~~~html-preview
      <svg>
        <defs><g id="row"><use href="#row"/><text>Revenue</text></g></defs>
        <use href="#row"/><text>Q4</text>
      </svg>
      ~~~
      """
    let result = try await search("Revenue", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… Revenue Q4 …")
    XCTAssertEqual(highlights(result), ["Revenue"])
  }

  func testChartCharacterDataIsLiteralAndOnlyItsTextCanMatch() async throws {
    let source = """
      ~~~html-preview
      <p hidden>Sales</p><svg><text><![CDATA[Sales > 100 &amp;]]></text></svg>
      ~~~
      """
    let result = try await search("Sales", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… Sales > 100 &amp; …")
    XCTAssertEqual(highlights(result), ["Sales"])
    let marker = try await search("CDATA", in: source)
    XCTAssertEqual(highlights(marker), [])
  }

  func testVisibleProseTakesPriorityOverEarlierHiddenMatches() async throws {
    let prefix = "```mermaid\ngraph TD\nA-->B\n```"
    let diagram = try await search("graph", in: prefix)
    XCTAssertEqual(String(diagram.snippet.characters), "… Mermaid …")
    XCTAssertEqual(highlights(diagram), [])

    let adjacent = try await search("graph", in: prefix + "\n\nRead the graph.")
    let firstLine = String(adjacent.snippet.characters).prefix { !$0.isNewline }
    XCTAssertTrue(firstLine.contains("Read the graph."))
    XCTAssertEqual(highlights(adjacent), ["graph"])

    let source = prefix + "\n\n" + String(repeating: "Context ", count: 24) + "Read the graph."
    let later = try await search("graph", in: source)
    XCTAssertTrue(String(later.snippet.characters.prefix(32)).contains("Read the graph."))
    XCTAssertEqual(highlights(later), ["graph"])
  }

  func testMixedBlocksKeepTheVisibleHitNearTheStartOfTheRow() async throws {
    let source = """
      ~~~okou-options
      {"title":"Plan","options":[{"id":"a","label":"A","preview":"收入"}],"actions":[{"type":"confirm","label":"OK"}]}
      ~~~
      ~~~html-preview
      <p hidden>收入</p><p>\(String(repeating: "季度数据", count: 33))📈 收入</p>
      ~~~
      """
    let result = try await search("收入", in: source)
    XCTAssertTrue(String(result.snippet.characters.prefix(24)).contains("📈 收入"))
    XCTAssertEqual(highlights(result), ["收入"])
    XCTAssertEqual(result.matchedRanges.count, 3)
  }

  func testImageOnlyPreviewKeepsContextWithoutHighlightingImageData() async throws {
    let image = "~~~html-preview\n<img src='data:image/png;base64,dGVzdA=='>\n~~~"
    let standalone = try await search("png", in: image)
    XCTAssertEqual(String(standalone.snippet.characters), "… HTML …")
    XCTAssertEqual(highlights(standalone), [])

    let withProse = try await search("png", in: "Chart attached\n\n" + image)
    XCTAssertTrue(String(withProse.snippet.characters).contains("Chart attached"))
    XCTAssertEqual(highlights(withProse), [])
  }

  func testLiteralExamplesAndUnfinishedPreviewsKeepSearchableCode() async throws {
    for source in [
      "```html\n<p hidden>Draft</p>\n```",
      "```html-preview\n<p hidden>Draft</p>",
      "~~~html-preview\n<p hidden>Draft</p>\n    ~~~",
      "> ~~~html-preview\n> <p hidden>Draft</p>\n> > ~~~",
      "````markdown\n```html-preview\n<p hidden>Draft</p>\n```\n````"
    ] {
      let result = try await search("Draft", in: source)
      XCTAssertTrue(String(result.snippet.characters).contains("<p hidden>Draft</p>"))
      XCTAssertEqual(highlights(result), ["Draft"])
    }
  }

  func testClosingIndentationIsRelativeToTheListItem() async throws {
    let source = "1. ~~~html-preview\n   <p hidden>Draft</p><p>Roadmap</p>\n      ~~~"
    let result = try await search("Draft", in: source)
    XCTAssertTrue(String(result.snippet.characters).contains("Roadmap"))
    XCTAssertFalse(String(result.snippet.characters).contains("Draft"))
    XCTAssertEqual(highlights(result), [])
  }

  func testStandaloneRecapHighlightsTheStepWithoutTheDiagram() async throws {
    let source = """
      ```workflow-recap
      {"version":1,"name":"daily","displayName":null,"recap":{
        "mermaid":"graph TD; A[Sales]-->B","steps":[{"title":"Sales"}],"outputs":[]}}
      ```
      """
    let result = try await search("Sales", in: source)
    XCTAssertEqual(String(result.snippet.characters), "… daily Sales …")
    XCTAssertEqual(highlights(result), ["Sales"])
  }
}

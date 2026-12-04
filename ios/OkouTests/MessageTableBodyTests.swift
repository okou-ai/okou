import XCTest

@testable import Okou

@MainActor
final class MessageTableBodyTests: XCTestCase {
  private let webURL = URL(string: "https://app.example.test")!

  func testTopLevelTableBecomesItsOwnUnitBetweenMarkdown() async throws {
    let plan = await plan(
      """
      Regional summary:

      | City | Owner | Revenue |
      | :--- | :---: | ---: |
      | Tokyo | **Aiko** | `$1,200` |
      | Kuala Lumpur | [Aisyah](https://example.com/a) | $640,000 |

      Totals follow.
      """)
    let units = leaves(plan.root)
    XCTAssertEqual(units.count, 3)
    guard case .markdown(let before, true) = units.first,
      case .table(let table) = units[1],
      case .markdown(let after, true) = units.last
    else { return XCTFail("Expected Markdown, a lifted table and Markdown") }
    XCTAssertTrue(String(before.characters).contains("Regional summary"))
    XCTAssertFalse(String(before.characters).contains("Tokyo"))
    XCTAssertTrue(String(after.characters).contains("Totals follow."))

    XCTAssertEqual(table.alignments, [.leading, .center, .trailing])
    XCTAssertEqual(
      table.rows.map { $0.map { String($0.characters) } },
      [
        ["City", "Owner", "Revenue"], ["Tokyo", "Aiko", "$1,200"],
        ["Kuala Lumpur", "Aisyah", "$640,000"]
      ])
    XCTAssertTrue(
      table.rows.joined().allSatisfy { cell in
        cell.runs.allSatisfy { $0.presentationIntent == nil }
      })
    XCTAssertEqual(
      table.rows[1][1].runs.first?.inlinePresentationIntent, .stronglyEmphasized)
    XCTAssertEqual(
      table.rows[1][2].runs.first?.inlinePresentationIntent?.contains(.code), true)
    XCTAssertEqual(
      table.rows[2][1].runs.first?.link?.absoluteString, "https://example.com/a")
    XCTAssertEqual(
      table.words,
      [
        ["City", "Tokyo", "Kuala", "Lumpur"], ["Owner", "Aiko", "Aisyah"],
        ["Revenue", "$1,200", "$640,000"]
      ])
    XCTAssertTrue(plan.hasStableHeight)
    XCTAssertTrue(plan.hasIndependentUnits)
    XCTAssertEqual(units[1].sizeKey, .table(table))
  }

  func testTablesThatTextualMustDrawStayInMarkdown() async throws {
    for source in [
      // A nested table keeps its list indentation.
      """
      - Item

        | A | B |
        | - | - |
        | 1 | 2 |
      """,
      // An image cell loads asynchronously, so its height is not stable.
      """
      | Chart |
      | - |
      | ![chart](https://example.com/chart.png) |
      """
    ] {
      let units = leaves(await plan(source).root)
      XCTAssertEqual(units.count, 1, source)
      guard case .markdown = units.first else { return XCTFail(source) }
    }
  }

  func testWideTablesShareWidthAboveEachColumnsLongestWord() {
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [100, 200], minimums: [60, 60], available: 400),
      [100, 200])
    // 900 pt of columns in a 300 pt container: 450 pt shared in proportion to what each column
    // needs beyond its longest word.
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [300, 600], minimums: [80, 120], available: 300),
      [158, 291])
    // Long words never squeeze below their own width.
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [300, 600], minimums: [300, 400], available: 300),
      [300, 400])
    // Before the scroll container reports its width, long columns stay readable.
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [300, 100], minimums: [60, 60], available: nil),
      [280, 100])
  }

  func testOnlyCellsWithShortCodeOutsideLinksNeedChips() throws {
    let options = AttributedString.MarkdownParsingOptions(
      interpretedSyntax: .inlineOnlyPreservingWhitespace)
    let chipped = try AttributedString(markdown: "Run `make` first", options: options)
    XCTAssertTrue(chipped.hasInlineCodeChips)
    XCTAssertNotEqual(chipped.withInlineCodeChips(), chipped)
    for markdown in [
      "**Aiko** and [the docs](https://example.com/a)",
      "Open [`make`](https://example.com/a)",
      "`\(String(repeating: "x", count: 41))`"
    ] {
      let plain = try AttributedString(markdown: markdown, options: options)
      XCTAssertFalse(plain.hasInlineCodeChips, markdown)
      XCTAssertEqual(plain.withInlineCodeChips(), plain, markdown)
    }
  }

  private func plan(_ source: String) async -> MessageRenderPlan {
    let markdown = MessageMarkdownCache(baseURL: webURL)
    let content = await markdown.content(for: source)
    return MessageRenderPlan(
      content: content, source: source,
      context: .init(webURL: webURL, action: nil, permissionMember: nil, artifacts: nil))
  }

  private func leaves(_ unit: MessageRenderPlan.Unit) -> [MessageRenderPlan.Unit] {
    guard case .group(let children, _) = unit else { return [unit] }
    return children.flatMap(leaves)
  }
}

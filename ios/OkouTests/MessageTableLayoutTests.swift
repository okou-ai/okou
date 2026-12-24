import Foundation
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class MessageTableLayoutTests: XCTestCase {
  func testDistinctWordsBreaksEastAsianScriptsAndPreservesUnbreakableTokens() async throws {
    let source = """
      | 中文说明 | 日本語と한국어 | 混合内容 | 代码片段 |
      | :--- | :---: | :--- | ---: |
      | 表格测量会按每个单元格逐字计算宽度导致列表滚动卡顿 | テーブルの列幅計算をキャッシュする \
      | 支持MessageTableLayout和iOS 26.2（推荐） | `make test` |
      | 中文、全角标点！ | 한국어테이블테스트 \
      | 参考https://example.com/a/b/c和foo_bar-baz与$1,200 \
      | `very_long_inline_code_exceeding_table_limit` |
      | 纯中文 | かなカナ | Kuala Lumpur | [`short`](https://example.com/s) |
      """
    let table = try await liftedTable(from: source)

    XCTAssertEqual(table.alignments, [.leading, .center, .leading, .trailing])
    XCTAssertEqual(table.words[0], [])
    XCTAssertEqual(table.words[1], [])
    XCTAssertEqual(
      table.words[2],
      [
        "MessageTableLayout", "iOS", "26.2", "https://example.com/a/b/c", "foo_bar-baz",
        "$1,200", "Kuala", "Lumpur"
      ])
    XCTAssertEqual(
      table.words[3],
      ["make", "test", "very_long_inline_code_exceeding_table_limit", "short"])
    XCTAssertEqual(table.chips, [[], [], [], ["make test"]])
    // Only row 1 column 3 (`make test`) draws a chip; row 2 exceeds 17 chars and row 3 is a link.
    XCTAssertEqual(table.chipCells, [7])
  }

  func testColumnWidthsFitAvailableWidthWithoutForcedOverflow() {
    // Compact tables keep their natural widths.
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [80, 120], minimums: [80, 80], available: 353),
      [80, 120])

    // 3-column prose table wraps inside available width instead of expanding to 1.5x viewport.
    let threeColumn = MessageTableLayout.columnWidths(
      natural: [94, 230, 360], minimums: [80, 80, 80], available: 353)
    XCTAssertLessThanOrEqual(threeColumn.reduce(0, +), 353)
    XCTAssertGreaterThanOrEqual(threeColumn.reduce(0, +), 350)
    XCTAssertTrue(threeColumn.allSatisfy { $0 >= 80 })
    XCTAssertLessThan(threeColumn[0], threeColumn[1])
    XCTAssertLessThan(threeColumn[1], threeColumn[2])

    // Short columns stay capped at their natural width rather than stretching to readableMinimum.
    let withShortColumn = MessageTableLayout.columnWidths(
      natural: [60, 230, 360], minimums: [80, 80, 80], available: 353)
    XCTAssertEqual(withShortColumn[0], 60)
    XCTAssertLessThanOrEqual(withShortColumn.reduce(0, +), 353)

    // 3-column table fits on 320 pt narrow phones (280 pt available) and 4-column fits on 393 pt.
    let narrowPhone = MessageTableLayout.columnWidths(
      natural: [120, 200, 260], minimums: [80, 80, 80], available: 280)
    XCTAssertLessThanOrEqual(narrowPhone.reduce(0, +), 280)
    XCTAssertTrue(narrowPhone.allSatisfy { $0 >= 80 })

    let fourColumn = MessageTableLayout.columnWidths(
      natural: [110, 140, 180, 210], minimums: [80, 80, 80, 80], available: 353)
    XCTAssertLessThanOrEqual(fourColumn.reduce(0, +), 353)
    XCTAssertTrue(fourColumn.allSatisfy { $0 >= 80 })

    // 5-column table overflows naturally to floorTotal when floors exceed available.
    let fiveColumn = MessageTableLayout.columnWidths(
      natural: [120, 150, 180, 200, 220], minimums: [80, 80, 80, 80, 80], available: 353)
    XCTAssertEqual(fiveColumn, [80, 80, 80, 80, 80])

    // Unbreakable words and inline code chips never squeeze below their floors.
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [200, 300], minimums: [140, 186], available: 300),
      [140, 186])

    // Provisional widths before containerWidth arrives cap wide columns while preserving floors.
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [360, 100], minimums: [80, 120], available: nil),
      [280, 100])
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [360, 300], minimums: [310, 80], available: nil),
      [310, 280])

    // Non-positive available widths fall back cleanly to floors.
    XCTAssertEqual(
      MessageTableLayout.columnWidths(natural: [120, 200], minimums: [80, 90], available: 0),
      [80, 90])
  }

  func testMetricsCacheRespectsReadableFloorCapsAndTracksEnvironmentChanges() async throws {
    let source = """
      | 中文列 | 长链接 | 短代码 |
      | :--- | :--- | :--- |
      | 这是一段不包含任何空格的纯中文表格说明内容 \
      | https://example.com/very/long/unbreakable/url/segment | `MessageTable` |
      """
    let table = try await liftedTable(from: source)
    let cache = MessageTableMetricsCache(countLimit: 16)

    let large = cache.metrics(for: table, dynamicTypeSize: .large, voiceOver: false)
    let largeAgain = cache.metrics(for: table, dynamicTypeSize: .large, voiceOver: false)
    XCTAssertEqual(large, largeAgain)
    XCTAssertEqual(large.chips[0], 0)
    XCTAssertEqual(large.minimums[0], MessageTableLayout.readableMinimum)
    XCTAssertEqual(
      large.minimums[1],
      MessageTableLayout.maximumMinimum + MessageTableLayout.horizontalPadding * 2)
    XCTAssertGreaterThan(large.chips[2], MessageTableLayout.readableMinimum)
    XCTAssertGreaterThanOrEqual(large.minimums[2], large.chips[2])

    // VoiceOver draws code as text rather than chip attachments.
    let voiceOver = cache.metrics(for: table, dynamicTypeSize: .large, voiceOver: true)
    XCTAssertEqual(voiceOver.chips, [0, 0, 0])

    // Larger Dynamic Type scales chip metrics without reusing the `.large` cache entry.
    let accessibility = cache.metrics(
      for: table, dynamicTypeSize: .accessibility3, voiceOver: false)
    XCTAssertGreaterThan(accessibility.chips[2], large.chips[2])

    // Length-prefixed digests keep distinct word boundaries separated.
    let first = MessageTable(
      alignments: [.leading], rows: [[AttributedString("ab c")]], words: [["ab", "c"]],
      chips: [[]], chipCells: [])
    let second = MessageTable(
      alignments: [.leading], rows: [[AttributedString("a bc")]], words: [["a", "bc"]],
      chips: [[]], chipCells: [])
    XCTAssertNotEqual(first.metricsDigest, second.metricsDigest)
  }

  func testTableViewLayoutSignatureAndMessageBodyEquality() async throws {
    let first = try await liftedTable(
      from: """
        | A | B |
        | - | - |
        | 1 | 2 |
        """)
    let second = try await liftedTable(
      from: """
        | A | B |
        | - | - |
        | 1 | 3 |
        """)

    XCTAssertEqual(MessageTableView(table: first), MessageTableView(table: first))
    XCTAssertNotEqual(MessageTableView(table: first), MessageTableView(table: second))

    let baseSignature = MessageTableLayout.Signature(
      table: first, font: .okou(.body), dynamicTypeSize: .large, legibilityWeight: .regular,
      voiceOver: false, columns: 2, minimums: [80, 80], chips: [0, 0], subviewCount: 6)
    let sameSignature = MessageTableLayout.Signature(
      table: first, font: .okou(.body), dynamicTypeSize: .large, legibilityWeight: .regular,
      voiceOver: false, columns: 2, minimums: [80, 80], chips: [0, 0], subviewCount: 6)
    let changedFont = MessageTableLayout.Signature(
      table: first, font: .okou(.body).scaled(by: 0.85), dynamicTypeSize: .large,
      legibilityWeight: .regular, voiceOver: false, columns: 2, minimums: [80, 80], chips: [0, 0],
      subviewCount: 6)
    let changedDynamicType = MessageTableLayout.Signature(
      table: first, font: .okou(.body), dynamicTypeSize: .xxLarge, legibilityWeight: .regular,
      voiceOver: false, columns: 2, minimums: [80, 80], chips: [0, 0], subviewCount: 6)
    let changedLegibility = MessageTableLayout.Signature(
      table: first, font: .okou(.body), dynamicTypeSize: .large, legibilityWeight: .bold,
      voiceOver: false, columns: 2, minimums: [80, 80], chips: [0, 0], subviewCount: 6)
    let changedTable = MessageTableLayout.Signature(
      table: second, font: .okou(.body), dynamicTypeSize: .large, legibilityWeight: .regular,
      voiceOver: false, columns: 2, minimums: [80, 80], chips: [0, 0], subviewCount: 6)
    XCTAssertEqual(baseSignature, sameSignature)
    XCTAssertNotEqual(baseSignature, changedFont)
    XCTAssertNotEqual(baseSignature, changedDynamicType)
    XCTAssertNotEqual(baseSignature, changedLegibility)
    XCTAssertNotEqual(baseSignature, changedTable)

    let url = try XCTUnwrap(URL(string: "https://chat.invalid"))
    let markdown = MessageMarkdownCache(baseURL: url)
    let insetZero = MessageBodyView(text: "Hello", baseURL: url, markdown: markdown)
    let insetSix = MessageBodyView(
      text: "Hello", baseURL: url, markdown: markdown,
      leadingProseInset: ConversationCollectionRow.assistantLeadingInset)
    let insetSixAgain = MessageBodyView(
      text: "Hello", baseURL: url, markdown: markdown,
      leadingProseInset: ConversationCollectionRow.assistantLeadingInset)
    XCTAssertEqual(insetSix, insetSixAgain)
    XCTAssertNotEqual(insetZero, insetSix)
  }

  private func liftedTable(from source: String) async throws -> MessageTable {
    let url = try XCTUnwrap(URL(string: "https://chat.invalid"))
    let markdown = MessageMarkdownCache(baseURL: url)
    let rendered = await markdown.renderPlan(
      for: source,
      context: .init(webURL: url, action: nil, permissionMember: nil, artifacts: nil))
    let plan = try XCTUnwrap(rendered)
    let tables = tables(in: plan.root)
    return try XCTUnwrap(tables.first)
  }

  private func tables(in unit: MessageRenderPlan.Unit) -> [MessageTable] {
    switch unit {
    case .group(let children, _): children.flatMap { tables(in: $0) }
    case .table(let table): [table]
    default: []
    }
  }
}

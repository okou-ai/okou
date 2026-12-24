import Foundation
import XCTest

@testable import Okou

@MainActor
final class MessageTableLayoutTests: XCTestCase {
  func testMarkdownTablePreservesTextAndLinkDestinationAcrossEdits() async throws {
    let url = try XCTUnwrap(URL(string: "https://chat.invalid"))
    let markdown = MessageMarkdownCache(baseURL: url)
    defer { markdown.clear() }
    let context = MessageRenderPlan.Context(
      webURL: url, action: nil, permissionMember: nil, artifacts: nil)
    for caption in ["中文说明", "日本語と한국어"] {
      let text = """
        | Language | Code | Reference |
        | :--- | :---: | ---: |
        | \(caption) | `make test` | [guide](https://example.invalid/manual) |
        """
      let rendered = await markdown.renderPlan(for: text, context: context)
      let table = try XCTUnwrap(tables(in: XCTUnwrap(rendered).root).first)
      XCTAssertEqual(
        table.rows.map { $0.map { String($0.characters) } },
        [["Language", "Code", "Reference"], [caption, "make test", "guide"]])
      let reference = try XCTUnwrap(table.rows.last?.last)
      XCTAssertEqual(reference.link?.absoluteString, "https://example.invalid/manual")
    }
  }

  private func tables(in unit: MessageRenderPlan.Unit) -> [MessageTable] {
    switch unit {
    case .group(let children, _): children.flatMap { tables(in: $0) }
    case .table(let table): [table]
    default: []
    }
  }
}

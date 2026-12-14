import Foundation
import XCTest

@testable import Okou

@MainActor
final class MessageHTMLPreviewTests: XCTestCase {
  func testClosingTheFenceRendersBeforeTheReplyIsSaved() async throws {
    let url = try XCTUnwrap(URL(string: "https://chat.invalid"))
    let cache = MessageMarkdownCache(baseURL: url)
    let source = "Before\n\n```html-preview\n<p>Sales</p>"
    let closed = source + "\n```\n\nAfter"
    let streaming = context(url, streaming: true)
    let partial = await cache.renderPlan(for: source, context: streaming)
    let pending = try XCTUnwrap(partial)
    XCTAssertEqual(previews(pending.root), [nil])
    XCTAssertFalse(pending.hasStableHeight)

    let complete = await cache.renderPlan(for: closed, context: streaming)
    let rendered = try XCTUnwrap(complete)
    XCTAssertEqual(previews(rendered.root), ["<p>Sales</p>"])
    XCTAssertFalse(rendered.hasStableHeight)
    let persisted = await cache.renderPlan(for: closed, context: context(url))
    XCTAssertEqual(previews(try XCTUnwrap(persisted).root), ["<p>Sales</p>"])
  }

  func testSourceRemainsCodeForOptOutInterruptionAndExamples() async throws {
    let url = try XCTUnwrap(URL(string: "https://chat.invalid"))
    let cache = MessageMarkdownCache(baseURL: url)
    let partial = "~~~html-preview\n<p>Sales</p>"
    let closed = partial + "\n~~~"
    let ordinary = closed.replacingOccurrences(of: "html-preview", with: "html")
    let nonReply = MessageRenderPlan.Context(
      webURL: url, action: nil, permissionMember: nil, artifacts: nil)
    for (text, options) in [
      (closed, context(url, enabled: false)), (partial, context(url)),
      (ordinary, context(url, streaming: true)), (closed, nonReply)
    ] {
      let plan = await cache.renderPlan(for: text, context: options)
      let root = try XCTUnwrap(plan).root
      XCTAssertTrue(previews(root).isEmpty)
      XCTAssertTrue(hasSource(root))
    }
  }

  private func context(_ url: URL, streaming: Bool = false, enabled: Bool = true)
    -> MessageRenderPlan.Context
  {
    .init(
      webURL: url,
      action: .init(threadID: "reply", isStreaming: streaming, htmlPreviewEnabled: enabled),
      permissionMember: nil, artifacts: nil)
  }

  private func previews(_ unit: MessageRenderPlan.Unit) -> [String?] {
    switch unit {
    case .group(let units, _): units.flatMap { previews($0) }
    case .htmlPreview(let code, _): [code]
    default: []
    }
  }

  private func hasSource(_ unit: MessageRenderPlan.Unit) -> Bool {
    switch unit {
    case .group(let units, _): units.contains { hasSource($0) }
    case .markdown(let content, _): String(content.characters).contains("<p>Sales</p>")
    default: false
    }
  }
}

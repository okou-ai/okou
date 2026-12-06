import CCStateSwiftUI
import ChatDataTestSupport
import SwiftUI
import UniformTypeIdentifiers
import XCTest

@testable import Okou

@MainActor
final class MessageTableBodyTests: XCTestCase {
  func testCopyAcrossWideTableCellsKeepsTextAndLinkedCodeDestination() async throws {
    let baseURL = URL(string: "https://tables.invalid")!
    let link = "https://docs.invalid/regional-report"
    let source = """
      Regional summary:

      | City | Workbook | Instructions |
      | --- | --- | --- |
      | **Kuala** Lumpur | quarterlyRevenueForecastWorkbook: Run `make` | Open [`guide`](\(link)) |

      Totals follow.
      """
    let host = UIHostingController(
      rootView: MessageBodyView(
        text: source, baseURL: baseURL, markdown: MessageMarkdownCache(baseURL: baseURL)))
    let window = try await mountNativeHost(host) {
      self.passage(in: $0, from: "Kuala Lumpur", through: "Open guide") != nil
    }
    defer { unmount(window) }
    copy(try XCTUnwrap(passage(in: window, from: "Kuala Lumpur", through: "Open guide")))

    let copied = try clipboardText(.plainText)
    XCTAssertNotNil(
      copied.range(
        of: #"^Kuala Lumpur[\s,]*quarterlyRevenueForecastWorkbook: Run make[\s,]*Open guide$"#,
        options: .regularExpression), copied)
    let html = try clipboardText(.html)
    XCTAssertTrue(html.contains("href=\"\(link)\""), html)
  }

  func testNestedTableRequestsItsImageAndCopiesOnlyTheCaption() async throws {
    let image = "chart00001.png"
    let fixture = ConversationHistoryFixture(
      rows: [],
      artifactResources: { request in
        guard request.httpMethod == "GET", let url = request.url else {
          throw URLError(.unsupportedURL)
        }
        if url.path == "/api/artifacts/by-url",
          URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?
            .first(where: { $0.name == "url" })?.value == "/artifacts/\(image)"
        {
          return ChatHTTPResponse(
            body: """
              {"filename":"Chart.png","contentType":"image/png","size":100,"preview":{"kind":"image"}}
              """)
        }
        guard url.path == "/api/artifact-references/\(image)" else {
          throw URLError(.unsupportedURL)
        }
        return ChatHTTPResponse(status: 404, body: #"{"error":{"message":"Image unavailable"}}"#)
      })
    let conversation = fixture.conversation()
    defer { conversation.close() }
    let source = """
      - Quarterly summary

        | Chart | Notes |
        | --- | --- |
        | ![Trend](/artifacts/\(image)) | **Read** chart notes |
      """
    let host = UIHostingController(
      rootView: StoreProvider(conversation.composer.store) {
        MessageBodyView(
          text: source, baseURL: conversation.webURL, markdown: conversation.messageMarkdown,
          artifacts: conversation.artifacts, loadsActions: true)
      })
    let window = try await mountNativeHost(host) {
      self.passage(in: $0, from: "Read chart", through: "notes") != nil
    }
    defer { unmount(window) }
    try await eventually(message: "The table did not request its image") {
      fixture.requests.values.withLock { $0.contains("GET /api/artifact-references/\(image)") }
    }
    let selection = try XCTUnwrap(passage(in: window, from: "Read chart", through: "notes"))
    let (input, range) = selection
    XCTAssertEqual(input.text(in: range), "Read chart notes")
    copy(selection)
    // A selection inside one cell is copied without the list item around the table.
    XCTAssertEqual(try clipboardText(.plainText), "Read chart notes")
  }

  private func passage(in window: UIWindow, from first: String, through last: String)
    -> (UIView & UITextInput, UITextRange)?
  {
    for case let input as (UIView & UITextInput) in nativeViews(in: window) {
      let beginning = input.beginningOfDocument
      guard let document = input.textRange(from: beginning, to: input.endOfDocument),
        let text = input.text(in: document)
      else { continue }
      let string = text as NSString
      let start = string.range(of: first)
      let end = string.range(of: last)
      guard start.location != NSNotFound, end.location != NSNotFound,
        NSMaxRange(start) <= end.location,
        let lower = input.position(from: beginning, offset: start.location),
        let upper = input.position(from: beginning, offset: NSMaxRange(end)),
        let selection = input.textRange(from: lower, to: upper)
      else { continue }
      return (input, selection)
    }
    return nil
  }

  private func copy(_ passage: (UIView & UITextInput, UITextRange)) {
    preserveNativePasteboard(for: self)
    UIPasteboard.general.string = UUID().uuidString
    let (input, range) = passage
    input.selectedTextRange = range
    input.copy(nil)
  }

  private func clipboardText(_ type: UTType) throws -> String {
    let pasteboard = UIPasteboard.general
    if let value = pasteboard.value(forPasteboardType: type.identifier) as? String { return value }
    let data = try XCTUnwrap(pasteboard.data(forPasteboardType: type.identifier))
    return try XCTUnwrap(String(data: data, encoding: .utf8))
  }
}

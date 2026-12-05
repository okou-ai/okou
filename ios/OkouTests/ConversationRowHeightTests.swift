import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ConversationRowHeightTests: XCTestCase {
  func testReopenReusesStoredAnswerHeightsUnlessDeliverablesOrActionsChangeTheRow() async throws {
    try preserveStoredRowHeights()
    let conversation = ConversationHistoryFixture(count: 0).conversation()
    defer { conversation.close() }
    let host = UIViewController()
    let window = try await mountNativeHost(host)
    defer { unmount(window) }
    let namespace = [UUID().uuidString]

    let progress = "Checking the logs before writing the report."
    let deliverable = "Drafted [Landing Page](https://landing.sites.vm7.io/)."
    let first = try await open(
      [
        answer("quiet", work: [progress]), answer("built", work: [progress, deliverable]),
        answer("answered", actions: true), answer("extended")
      ], in: host, conversation: conversation, namespace: namespace, drawnHeight: { _ in 120 })
    XCTAssertEqual(first, ["quiet": 120, "built": 120, "answered": 120, "extended": 120])

    // The reopened rows draw at another height, so a reused height differs from a new measurement.
    let reopened = try await open(
      [
        answer("quiet", work: [progress]), answer("built", work: [progress, deliverable]),
        answer("answered", actions: true), answer("extended", actions: true)
      ], in: host, conversation: conversation, namespace: namespace, drawnHeight: { _ in 80 })
    XCTAssertEqual(reopened, ["quiet": 120, "built": 80, "answered": 120, "extended": 80])
  }

  func testWindowLargerThanTheLiveHostLimitSettlesEveryRowAtItsOwnHeight() async throws {
    try preserveStoredRowHeights()
    let conversation = ConversationHistoryFixture(count: 0).conversation()
    defer { conversation.close() }
    let host = UIViewController()
    let window = try await mountNativeHost(host)
    defer { unmount(window) }
    let namespace = [UUID().uuidString]
    // More rows than offscreen hosts may stay alive at once, each drawn at a distinct height.
    let rows = (0..<14).map { answer("answer-\($0)") }
    let drawn = Dictionary(
      uniqueKeysWithValues: rows.enumerated().map { ($1.id, CGFloat(40 + 10 * $0)) })

    let first = try await open(
      rows, in: host, conversation: conversation, namespace: namespace,
      drawnHeight: { drawn[$0] ?? 0 })
    XCTAssertEqual(first, drawn)

    // Every row settled, so reopening reuses each stored height instead of measuring again.
    let reopened = try await open(
      rows, in: host, conversation: conversation, namespace: namespace,
      drawnHeight: { _ in 300 })
    XCTAssertEqual(reopened, drawn)
  }

  private func open(
    _ rows: [ConversationCollectionRow], in host: UIViewController,
    conversation: ConversationStore, namespace: [String],
    drawnHeight: @escaping (String) -> CGFloat
  ) async throws -> [String: CGFloat] {
    let source = ConversationCollectionView(
      rows: rows, markdown: conversation.messageMarkdown,
      renderContext: { _ in
        .init(
          webURL: conversation.webURL, action: nil, permissionMember: nil,
          artifacts: conversation.artifacts)
      }, measurements: ConversationMeasurementCache(namespace: namespace),
      anchor: ConversationScrollAnchor(), scroll: ConversationCollectionScroll(),
      followsBottom: false, phaseChanged: { _ in }, metricsChanged: { _ in },
      rowsPresented: { _ in }, refresh: {},
      content: { row, _ in DrawnRow(height: drawnHeight(row.id)) })
    let measurer = ConversationRowMeasurer<DrawnRow> {
      ConversationMeasurementInput(
        controller: host, source: source, defersHostedMeasurement: false)
    }
    defer { measurer.close() }
    let width = host.view.bounds.width
    let traits = host.traitCollection
    let layout = ConversationMeasurementLayout(
      width: width, category: traits.preferredContentSizeCategory,
      environment: ConversationRowMeasurer<DrawnRow>.diskLayout(width: width, traits: traits))
    let result = await measurer.prepareMissingRows(
      rows, source: source, layout: layout, preparedMeasurements: [:], isCurrent: { true })
    let prepared = try XCTUnwrap(result)
    // The list stores the settled heights once it applies the prepared rows.
    await ConversationHeightDiskCache.shared.store(prepared.settledHeights)
    return prepared.measurements.mapValues(\.height)
  }

  private func answer(
    _ id: String, work: [String] = [], actions: Bool = false
  ) -> ConversationCollectionRow {
    let message = ChatMessage(
      id: id, role: .assistant, text: "The report is ready for review.", createdAt: .now,
      isQueued: false, isError: false)
    return ConversationCollectionRow(
      content: .message(
        message, showsAvatar: true, topSpacing: 24, pendingRetry: nil, isSending: false,
        showsActions: actions, collapsedWorkSources: work))
  }

  /// `ConversationHeightDiskCache.shared` keeps its file in the test host's caches directory.
  private func preserveStoredRowHeights() throws {
    let file = try XCTUnwrap(
      FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
    ).appendingPathComponent("ConversationHeights-v1.json")
    let previous =
      try FileManager.default.fileExists(atPath: file.path) ? Data(contentsOf: file) : nil
    addTeardownBlock {
      if let previous {
        try previous.write(to: file, options: .atomic)
      } else if FileManager.default.fileExists(atPath: file.path) {
        try FileManager.default.removeItem(at: file)
      }
    }
  }
}

/// Rows draw at a fixed height chosen by each case.
private struct DrawnRow: View {
  let height: CGFloat

  var body: some View { Color.clear.frame(height: height) }
}

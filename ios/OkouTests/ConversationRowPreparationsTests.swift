import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ConversationRowPreparationsTests: XCTestCase {
  func testBottomRowsAreShownOnceTheyFillTheViewportWhileTheRowsAboveMeasure() {
    let layout = measurementLayout(width: 393)
    let rows = (0..<6).map { answer("answer-\($0)") } + [finished("Finished")]
    let ids = rows.map(\.id)
    func sizes(_ heights: [String: CGFloat]) -> [String: ConversationMeasurementCache.Measurement] {
      Dictionary(
        uniqueKeysWithValues: rows.compactMap { row in
          heights[row.id].map { (row.id, measurement(row, layout, $0)) }
        })
    }

    // Nothing is measured yet: only the four lowest rows are measured first.
    let first = ConversationRowPreparations().plan(
      rows, missing: rows, sizes: [:], bottomFirst: 852)
    XCTAssertNil(first.shown)
    XCTAssertEqual(first.measure.map(\.id), Array(ids[3...]))

    // The measured bottom is shorter than the viewport: the four rows above it come next.
    let short = sizes(["answer-5": 600, "conversation-finished": 40])
    let growing = ConversationRowPreparations().plan(
      rows, missing: Array(rows[..<5]), sizes: short, bottomFirst: 852)
    XCTAssertNil(growing.shown)
    XCTAssertEqual(growing.measure.map(\.id), Array(ids[1..<5]))

    // The measured bottom fills the viewport: it is shown and every row above keeps measuring.
    let filled = sizes(["answer-4": 600, "answer-5": 600, "conversation-finished": 40])
    let shown = ConversationRowPreparations().plan(
      rows, missing: Array(rows[..<4]), sizes: filled, bottomFirst: 852)
    XCTAssertEqual(shown.shown?.map(\.id), Array(ids[4...]))
    XCTAssertEqual(shown.measure.map(\.id), Array(ids[..<4]))

    // Without bottom-first presentation the whole window measures before anything is shown.
    let whole = ConversationRowPreparations().plan(
      rows, missing: Array(rows[..<4]), sizes: filled, bottomFirst: nil)
    XCTAssertNil(whole.shown)
    XCTAssertEqual(whole.measure.map(\.id), Array(ids[..<4]))
  }

  func testRunningBottomRowsHoldBackTheRowsAboveUntilTheyFinish() {
    let preparations = ConversationRowPreparations()
    let rows = (0..<6).map { answer("answer-\($0)") } + [finished("Finished")]
    _ = start(Array(rows[3...]), in: preparations)

    let plan = preparations.plan(rows, missing: rows, sizes: [:], bottomFirst: 852)

    XCTAssertNil(plan.shown)
    XCTAssertTrue(plan.measure.isEmpty)
  }
  func testLateFinishedRowChangeKeepsTheRunningWindowAndMeasuresOnlyThatRow() throws {
    let preparations = ConversationRowPreparations()
    let answers = (0..<4).map { answer("answer-\($0)") }
    let window = answers + [finished("Finished")]
    let running = start(window, in: preparations)

    // The finished row changes while the window is still being measured.
    let uncovered = preparations.keep(covering: answers + [finished("Finished in 4s")])

    XCTAssertEqual(uncovered.map(\.id), ["conversation-finished"])
    XCTAssertTrue(preparations.isRunning(running))
    let changed = try XCTUnwrap(uncovered.first)
    XCTAssertEqual(changed, finished("Finished in 4s"))
  }

  func testMeasurementWhoseRowsAreMostlyGoneStopsAndItsRowsMoveToTheNewOne() {
    let preparations = ConversationRowPreparations()
    let running = start((0..<4).map { answer("answer-\($0)") }, in: preparations)

    let missing = [answer("answer-0"), answer("answer-4"), answer("answer-5")]
    let uncovered = preparations.keep(covering: missing)

    XCTAssertEqual(uncovered, missing)
    XCTAssertFalse(preparations.isRunning(running))
  }

  func testFinishedHeightsWaitForTheRestOfTheWindowAndClearWithANewLayout() throws {
    let preparations = ConversationRowPreparations()
    let layout = measurementLayout(width: 393)
    let row = finished("Finished in 4s")
    let quick = start([row], in: preparations)
    let cancelled = start([answer("answer-0")], in: preparations)
    _ = preparations.keep(covering: [row])

    XCTAssertNil(
      preparations.finish(
        cancelled, measurements: ["answer-0": measurement(answer("answer-0"), layout, 40)],
        requested: [row, answer("answer-0")]))
    XCTAssertNotNil(
      preparations.finish(
        quick, measurements: [row.id: measurement(row, layout, 32)],
        requested: [row, answer("answer-0")]))
    let reused = preparations.reusableMeasurements(
      for: [row, answer("answer-0")], layout: layout, displayed: [:],
      cache: ConversationMeasurementCache())
    XCTAssertEqual(reused.mapValues(\.height), [row.id: 32])
    XCTAssertTrue(
      preparations.reusableMeasurements(
        for: [row], layout: measurementLayout(width: 430), displayed: [:],
        cache: ConversationMeasurementCache()
      ).isEmpty)

    preparations.cancelAll()
    XCTAssertTrue(
      preparations.reusableMeasurements(
        for: [row], layout: layout, displayed: [:], cache: ConversationMeasurementCache()
      ).isEmpty)
  }

  func testWindowFinishingAfterTheChangedRowKeepsTheChangedRowsNewSize() throws {
    let preparations = ConversationRowPreparations()
    let layout = measurementLayout(width: 393)
    let answers = (0..<4).map { answer("answer-\($0)") }
    let window = start(answers + [finished("Finished")], in: preparations)
    let latest = answers + [finished("Finished in 4s")]
    let changed = start(preparations.keep(covering: latest), in: preparations)

    let changedSizes = try XCTUnwrap(
      preparations.finish(
        changed, measurements: ["conversation-finished": measurement(latest[4], layout, 32)],
        requested: latest))
    var windowSizes = Dictionary(
      uniqueKeysWithValues: answers.map { ($0.id, measurement($0, layout, 120)) })
    windowSizes["conversation-finished"] = measurement(finished("Finished"), layout, 20)
    let current = try XCTUnwrap(
      preparations.finish(window, measurements: windowSizes, requested: latest))

    XCTAssertEqual(changedSizes.count, 1)
    XCTAssertEqual(Set(current.map(\.row.id)), Set(answers.map(\.id)))
    let reused = preparations.reusableMeasurements(
      for: latest, layout: layout, displayed: [:], cache: ConversationMeasurementCache())
    XCTAssertEqual(reused.count, latest.count)
    XCTAssertEqual(reused["conversation-finished"]?.height, 32)
  }

  private func start(
    _ rows: [ConversationCollectionRow], in preparations: ConversationRowPreparations
  ) -> UUID {
    var started: UUID?
    preparations.start(rows) { id in
      started = id
      return Task {}
    }
    return started ?? UUID()
  }

  private func measurementLayout(width: CGFloat) -> ConversationMeasurementLayout {
    let traits = UITraitCollection(preferredContentSizeCategory: .large)
    return ConversationMeasurementLayout(
      width: width, category: .large,
      environment: ConversationRowMeasurer<EmptyView>.diskLayout(width: width, traits: traits))
  }

  private func measurement(
    _ row: ConversationCollectionRow, _ layout: ConversationMeasurementLayout, _ height: CGFloat
  ) -> ConversationMeasurementCache.Measurement {
    ConversationMeasurementCache.Measurement(
      row: row, width: layout.width, category: layout.category, environment: layout.environment,
      height: height)
  }

  private func finished(_ label: String) -> ConversationCollectionRow {
    ConversationCollectionRow(content: .finished(label: label, followups: nil, showsAvatar: false))
  }

  private func answer(_ id: String) -> ConversationCollectionRow {
    let message = ChatMessage(
      id: id, role: .assistant, text: "The report is ready for review.",
      createdAt: Date(timeIntervalSince1970: 0), isQueued: false, isError: false)
    return ConversationCollectionRow(
      content: .message(
        message, showsAvatar: true, topSpacing: 24, pendingRetry: nil, isSending: false,
        showsActions: false, collapsedWorkSources: []))
  }
}

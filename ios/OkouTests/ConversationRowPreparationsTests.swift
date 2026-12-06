import ChatDomain
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ConversationRowPreparationsTests: XCTestCase {
  func testLateFinishedRowChangeKeepsTheRunningWindowAndMeasuresOnlyThatRow() async throws {
    let preparations = ConversationRowPreparations()
    let answers = (0..<4).map { answer("answer-\($0)") }
    let window = answers + [finished("Finished")]
    let latest = answers + [finished("Finished in 4s")]
    let gate = ModelResponseGate()
    let layout = measurementLayout(width: 393)
    let sizes = Dictionary(
      uniqueKeysWithValues: window.map { ($0.id, measurement($0, layout, 40)) })
    var completed: [ConversationMeasurementCache.Measurement]?
    var worker: Task<Void, Never>?
    preparations.start(window) { id in
      let task = Task {
        await gate.wait()
        guard !Task.isCancelled else { return }
        completed = preparations.finish(id, measurements: sizes, requested: latest)
      }
      worker = task
      return task
    }

    // The finished row changes while the window is still being measured.
    let uncovered = preparations.keep(covering: latest)
    gate.open()
    let task = try XCTUnwrap(worker)
    await task.value

    XCTAssertEqual(uncovered.map(\.id), ["conversation-finished"])
    XCTAssertEqual(Set(try XCTUnwrap(completed).map(\.row.id)), Set(answers.map(\.id)))
    let changed = try XCTUnwrap(uncovered.first)
    XCTAssertEqual(changed, finished("Finished in 4s"))
  }

  func testMeasurementWhoseRowsAreMostlyGoneStopsAndItsRowsMoveToTheNewOne() async {
    let preparations = ConversationRowPreparations()
    let gate = ModelResponseGate()
    let worker = Task { await gate.wait() }
    preparations.start((0..<4).map { answer("answer-\($0)") }) { _ in worker }

    let missing = [answer("answer-0"), answer("answer-4"), answer("answer-5")]
    let uncovered = preparations.keep(covering: missing)

    XCTAssertEqual(uncovered, missing)
    gate.open()
    await worker.value
    XCTAssertTrue(worker.isCancelled)
  }

  func testFinishedHeightsWaitForTheRestOfTheWindowAndClearWithANewLayout() throws {
    let preparations = ConversationRowPreparations()
    let layout = measurementLayout(width: 393)
    let row = finished("Finished in 4s")
    let quick = try start([row], in: preparations)
    let cancelled = try start([answer("answer-0")], in: preparations)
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
    let window = try start(answers + [finished("Finished")], in: preparations)
    let latest = answers + [finished("Finished in 4s")]
    let changed = try start(preparations.keep(covering: latest), in: preparations)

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
  ) throws -> UUID {
    var started: UUID?
    preparations.start(rows) { id in
      started = id
      return Task {}
    }
    return try XCTUnwrap(started)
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

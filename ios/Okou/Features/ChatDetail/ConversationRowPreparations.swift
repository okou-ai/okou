import SwiftUI

/// Hosted row measurements running for the requested width, category, and environment.
///
/// A newer row revision keeps a running measurement whose rows it mostly still needs, and
/// measures only the rows that no running measurement covers. Restarting instead would measure
/// the whole render window again whenever one row changes late, such as the finished row.
@MainActor
final class ConversationRowPreparations {
  private struct Running {
    let rows: [String: ConversationCollectionRow]
    let task: Task<Void, Never>

    func covers(_ row: ConversationCollectionRow) -> Bool {
      rows[row.id]?.hasSameMeasuredLayout(as: row) == true
    }
  }

  private var running: [UUID: Running] = [:]
  /// Finished measurements that wait until every requested row is measured.
  private(set) var measured: [String: ConversationMeasurementCache.Measurement] = [:]

  func isRunning(_ id: UUID) -> Bool { running[id] != nil }

  /// Measurement-only probe support.
  var runningCount: Int { running.count }

  /// Sizes the rows can reuse at the layout: displayed first, then just measured, then cached.
  func reusableMeasurements(
    for rows: [ConversationCollectionRow], layout: ConversationMeasurementLayout,
    displayed: [String: ConversationMeasurementCache.Measurement],
    cache: ConversationMeasurementCache
  ) -> [String: ConversationMeasurementCache.Measurement] {
    var result: [String: ConversationMeasurementCache.Measurement] = [:]
    for row in rows {
      let current = [displayed[row.id], measured[row.id]].lazy.compactMap { $0 }.first {
        $0.row.hasSameMeasuredLayout(as: row) && $0.width == layout.width
          && $0.category == layout.category && $0.environment == layout.environment
      }
      result[row.id] =
        current?.withRow(row)
        ?? cache.measurement(
          for: row, width: layout.width, category: layout.category,
          environment: layout.environment)
    }
    return result
  }

  /// Keeps each running measurement that still covers at least half of its rows and returns
  /// the missing rows that none of them covers.
  func keep(covering missing: [ConversationCollectionRow]) -> [ConversationCollectionRow] {
    var uncovered = missing
    for (id, preparation) in running {
      let covered = Set(missing.filter(preparation.covers).map(\.id))
      if covered.count * 2 >= preparation.rows.count {
        uncovered.removeAll { covered.contains($0.id) }
      } else {
        preparation.task.cancel()
        running[id] = nil
      }
    }
    return uncovered
  }

  func start(
    _ rows: [ConversationCollectionRow], operation: (UUID) -> Task<Void, Never>
  ) {
    let id = UUID()
    let rowsByID = Dictionary(rows.map { ($0.id, $0) }, uniquingKeysWith: { _, newest in newest })
    running[id] = Running(rows: rowsByID, task: operation(id))
  }

  /// Records a finished measurement and returns the sizes that still match the requested rows,
  /// or nil when the measurement was cancelled.
  ///
  /// A measurement that started earlier can finish after the one measuring a row's newer
  /// revision, so its size for that row must not replace the newer one.
  func finish(
    _ id: UUID, measurements: [String: ConversationMeasurementCache.Measurement],
    requested rows: [ConversationCollectionRow]
  ) -> [ConversationMeasurementCache.Measurement]? {
    guard running.removeValue(forKey: id) != nil else { return nil }
    let requested = Dictionary(rows.map { ($0.id, $0) }, uniquingKeysWith: { _, newest in newest })
    let current = measurements.values.filter {
      requested[$0.row.id]?.hasSameMeasuredLayout(as: $0.row) == true
    }
    for measurement in current { measured[measurement.row.id] = measurement }
    return current
  }

  /// Cancels every running measurement and releases finished ones, as publishing the requested
  /// rows or a new width, category, or environment requires.
  func cancelAll() {
    for preparation in running.values { preparation.task.cancel() }
    running.removeAll()
    measured.removeAll()
  }
}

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

  /// Missing rows to measure next and, while no message is shown, the bottom rows to show first.
  struct Plan {
    var measure: [ConversationCollectionRow]
    var shown: [ConversationCollectionRow]?
  }

  /// Rows measured at a time above the measured bottom until it fills the viewport.
  private static let bottomBatch = 4

  /// Keeps running measurements that still cover most of their rows and plans the missing rest.
  ///
  /// Given a `bottomFirst` viewport height, the window's measured bottom rows are shown once
  /// they fill that height, while the rows above them keep measuring. Until then, only the rows
  /// just above the measured bottom are measured, so the first screen does not wait for the
  /// whole window. A row is never shown before it is measured.
  func plan(
    _ rows: [ConversationCollectionRow], missing: [ConversationCollectionRow],
    sizes: [String: ConversationMeasurementCache.Measurement], bottomFirst viewport: CGFloat?
  ) -> Plan {
    let uncovered = keep(covering: missing)
    guard let viewport, viewport > 0 else { return Plan(measure: uncovered) }
    var start = rows.count
    var height: CGFloat = 0
    while start > 0, let size = sizes[rows[start - 1].id] {
      height += size.height
      start -= 1
    }
    if start < rows.count, height >= viewport {
      return Plan(measure: uncovered, shown: Array(rows[start...]))
    }
    let next = Set(rows[max(0, start - Self.bottomBatch)..<start].map(\.id))
    return Plan(measure: uncovered.filter { next.contains($0.id) })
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

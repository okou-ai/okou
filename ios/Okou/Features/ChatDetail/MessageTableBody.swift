import CryptoKit
import Foundation

/// A top-level Markdown table that `MessageTableView` lays out in one pass instead of Textual's
/// grid. Cells keep their inline Markdown attributes without block intents, so equal tables
/// compare equal across parses.
struct MessageTable: Hashable, Sendable {
  enum Alignment: Hashable, Sendable {
    case leading, center, trailing
  }

  let alignments: [Alignment]
  /// The header row first. Every row has one cell per column.
  let rows: [[AttributedString]]
  /// Per column, its distinct unbreakable word tokens. East Asian scripts break naturally across
  /// lines instead of forming whole-sentence words; Latin words, identifiers, numbers, and URLs
  /// remain intact so narrow columns break between words where they can.
  let words: [[String]]
  /// Per column, the distinct code of its inline code chips, which are at most
  /// `OkouInlineCodeChip.maximumTableLength` characters. A chip cannot wrap, so the view keeps a
  /// column at least as wide as its widest chip.
  let chips: [[String]]
  /// Row-major indices (`row * columns + column`) of cells that draw inline code chips.
  let chipCells: Set<Int>
  /// Length-prefixed SHA-256 digest of `words` and `chips` for stateless measurement cache keys.
  let metricsDigest: Data

  init(
    alignments: [Alignment], rows: [[AttributedString]], words: [[String]], chips: [[String]],
    chipCells: Set<Int>
  ) {
    self.alignments = alignments
    self.rows = rows
    self.words = words
    self.chips = chips
    self.chipCells = chipCells
    self.metricsDigest = Self.computeMetricsDigest(words: words, chips: chips)
  }

  private static func computeMetricsDigest(words: [[String]], chips: [[String]]) -> Data {
    var hasher = SHA256()
    func feed(_ value: Int) {
      var littleEndian = UInt64(value).littleEndian
      withUnsafeBytes(of: &littleEndian) { hasher.update(bufferPointer: $0) }
    }
    func feed(_ groups: [[String]]) {
      feed(groups.count)
      for group in groups {
        feed(group.count)
        for item in group {
          let bytes = Data(item.utf8)
          feed(bytes.count)
          hasher.update(data: bytes)
        }
      }
    }
    feed(words)
    feed(chips)
    return Data(hasher.finalize())
  }
}

enum MessageTableBody {
  enum Block {
    case markdown(AttributedString)
    case table(MessageTable)
  }

  /// Lifts top-level tables out of a Markdown fragment. A table inside a list or quote, or one
  /// that `liftable` rejects, stays in its fragment so Textual keeps drawing it.
  static func blocks(
    _ content: AttributedString, liftable: (AttributedString) -> Bool
  ) -> [Block] {
    var blocks: [Block] = []
    var cursor = content.startIndex
    var visited = Set<Int>()
    for run in content.runs {
      guard let outer = run.presentationIntent?.components.last,
        case .table(let columns) = outer.kind, visited.insert(outer.identity).inserted
      else { continue }
      let end =
        content.runs.last(where: { candidate in
          guard let last = candidate.presentationIntent?.components.last,
            case .table = last.kind
          else { return false }
          return last.identity == outer.identity
        })?.range.upperBound ?? run.range.upperBound
      let original = AttributedString(content[run.range.lowerBound..<end])
      guard liftable(original), let table = table(original, columns: columns) else { continue }
      if cursor < run.range.lowerBound {
        blocks.append(.markdown(AttributedString(content[cursor..<run.range.lowerBound])))
      }
      blocks.append(.table(table))
      cursor = end
    }
    guard !blocks.isEmpty else { return [.markdown(content)] }
    if cursor < content.endIndex { blocks.append(.markdown(AttributedString(content[cursor...]))) }
    return blocks
  }

  private static func table(
    _ original: AttributedString, columns: [PresentationIntent.TableColumn]
  ) -> MessageTable? {
    guard !columns.isEmpty else { return nil }
    var order: [Int] = []
    var cells: [Int: [Int: AttributedString]] = [:]
    for run in original.runs {
      guard let components = run.presentationIntent?.components else { continue }
      var column: Int?
      var row: Int?
      for component in components {
        switch component.kind {
        case .tableCell(let index) where column == nil: column = index
        case .tableHeaderRow where row == nil, .tableRow where row == nil:
          row = component.identity
        default: break
        }
      }
      guard let column, let row, columns.indices.contains(column) else { continue }
      if cells[row] == nil {
        order.append(row)
        cells[row] = [:]
      }
      var text = AttributedString(original[run.range])
      text.presentationIntent = nil
      cells[row, default: [:]][column, default: AttributedString()].append(text)
    }
    guard !order.isEmpty else { return nil }
    let rows: [[AttributedString]] = order.map { row in
      columns.indices.map { column in cells[row]?[column] ?? AttributedString() }
    }
    let words: [[String]] = columns.indices.map { column in
      distinctWords(in: rows.map { row in row[column] })
    }
    let (chips, chipCells) = collectChips(in: rows, columns: columns.count)
    return MessageTable(
      alignments: columns.map { column -> MessageTable.Alignment in
        switch column.alignment {
        case .center: .center
        case .right: .trailing
        default: .leading
        }
      },
      rows: rows, words: words, chips: chips, chipCells: chipCells)
  }

  private static func distinctWords(in cells: [AttributedString]) -> [String] {
    var seen = Set<Substring>()
    var words: [String] = []
    for cell in cells {
      let text = String(cell.characters)
      for word in text.split(whereSeparator: isWordBoundary) where seen.insert(word).inserted {
        words.append(String(word))
      }
    }
    return words
  }

  private static func isWordBoundary(_ character: Character) -> Bool {
    character.isWhitespace || character.unicodeScalars.contains(where: isBreakableEastAsian)
  }

  private static func isBreakableEastAsian(_ scalar: Unicode.Scalar) -> Bool {
    if scalar.properties.isIdeographic { return true }
    switch scalar.value {
    case 0x1100...0x11FF, 0x2E80...0x2FDF, 0x3000...0x33FF, 0xA960...0xA97F, 0xAC00...0xD7FF,
      0xFE30...0xFE4F, 0xFF00...0xFFEF:
      return true
    default:
      return false
    }
  }

  private static func collectChips(
    in rows: [[AttributedString]], columns: Int
  ) -> (chips: [[String]], chipCells: Set<Int>) {
    var chips: [[String]] = Array(repeating: [], count: columns)
    var seen: [Set<String>] = Array(repeating: [], count: columns)
    var chipCells = Set<Int>()
    for (rowIndex, row) in rows.enumerated() {
      for (columnIndex, cell) in row.enumerated() {
        let cellChips = cell.inlineCodeChips(maximumLength: OkouInlineCodeChip.maximumTableLength)
        guard !cellChips.isEmpty else { continue }
        chipCells.insert(rowIndex * columns + columnIndex)
        for code in cellChips where seen[columnIndex].insert(code).inserted {
          chips[columnIndex].append(code)
        }
      }
    }
    return (chips, chipCells)
  }
}

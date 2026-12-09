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
  /// Per column, its distinct whitespace-separated words. The view measures them so a column
  /// is never narrower than its widest word, which character counts cannot predict.
  let words: [[String]]
  /// Per column, the distinct code of its inline code chips, which are at most
  /// `OkouInlineCodeChip.maximumTableLength` characters. A chip cannot wrap, so the view keeps a
  /// column at least as wide as its widest chip.
  let chips: [[String]]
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
    let chips: [[String]] = columns.indices.map { column in
      distinctChips(in: rows.map { row in row[column] })
    }
    return MessageTable(
      alignments: columns.map { column -> MessageTable.Alignment in
        switch column.alignment {
        case .center: .center
        case .right: .trailing
        default: .leading
        }
      },
      rows: rows, words: words, chips: chips)
  }

  private static func distinctWords(in cells: [AttributedString]) -> [String] {
    var seen = Set<Substring>()
    var words: [String] = []
    for cell in cells {
      let text = String(cell.characters)
      for word in text.split(whereSeparator: \.isWhitespace) where seen.insert(word).inserted {
        words.append(String(word))
      }
    }
    return words
  }

  private static func distinctChips(in cells: [AttributedString]) -> [String] {
    var seen = Set<String>()
    var chips: [String] = []
    for cell in cells {
      for code in cell.inlineCodeChips(maximumLength: OkouInlineCodeChip.maximumTableLength)
      where seen.insert(code).inserted {
        chips.append(code)
      }
    }
    return chips
  }
}

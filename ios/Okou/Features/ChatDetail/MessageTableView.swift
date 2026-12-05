import SwiftUI
import Textual
import UIKit

/// Draws a lifted Markdown table in one layout pass, styled like Web `.wmde-markdown table`:
/// gray-400 border with an 8 pt radius, gray-100 header row, every second row at gray-100 / 50 %,
/// and no cell dividers. The table's `Overflow` owns one character-level selection across all
/// cells, as it does for Textual's tables, without Textual's grid.
///
/// A cell is a `PlainInlineText`: one `Text` with the message's inline styles and tappable links,
/// and none of `InlineText`'s per-cell state, overlays and geometry observers. Only a cell with
/// an inline code chip stays an `InlineText`, because chips are attachments that only it draws.
struct MessageTableView: View {
  let table: MessageTable
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  /// VoiceOver reads inline code as text; the drawn chips are for sighted reading.
  @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
  /// GitHub cell style: 0.25 em of line spacing at the body size.
  @ScaledMetric(relativeTo: .body) private var lineSpacing: CGFloat = 4.25

  var body: some View {
    let columns = table.alignments.count
    let chips = chipWidths()
    let minimums = minimumWidths(chips: chips)
    Overflow { state in
      MessageTableLayout(
        columns: columns, minimums: minimums, chips: chips, containerWidth: state.containerWidth
      ) {
        ForEach(table.rows.indices, id: \.self) { row in
          Rectangle().fill(background(row))
        }
        ForEach(table.rows.indices, id: \.self) { row in
          ForEach(0..<columns, id: \.self) { column in
            cell(row: row, column: column)
          }
        }
      }
      .clipShape(RoundedRectangle(cornerRadius: OkouRadius.small, style: .continuous))
      .overlay(
        RoundedRectangle(cornerRadius: OkouRadius.small, style: .continuous)
          .strokeBorder(OkouColor.gray400, lineWidth: OkouSpace.hairline)
      )
    }
    .id(voiceOver)
  }

  private func background(_ row: Int) -> Color {
    if row == 0 { return OkouColor.stateSelected }
    return row.isMultiple(of: 2) ? OkouColor.stateHover : .clear
  }

  private func cell(row: Int, column: Int) -> some View {
    let content = table.rows[row][column]
    let alignment = table.alignments[column]
    return Group {
      if !voiceOver
        && content.hasInlineCodeChips(maximumLength: OkouInlineCodeChip.maximumTableLength)
      {
        InlineText(String(content.characters), parser: MessageTableCellParser(content: content))
          .textual.textSelection(.disabled)
      } else {
        PlainInlineText(content)
      }
    }
    .fontWeight(row == 0 ? .semibold : .regular)
    .lineSpacing(lineSpacing)
    .multilineTextAlignment(alignment.text)
    .padding(.vertical, MessageTableLayout.verticalPadding)
    .padding(.horizontal, MessageTableLayout.horizontalPadding)
    .frame(maxWidth: .infinity, alignment: alignment.frame)
  }

  /// The widest word of each column at the reader's body size, so narrow columns break between
  /// words where they can. Unspaced scripts fall back to the capped minimum. A column with a
  /// chip keeps at least that chip's width.
  private func minimumWidths(chips: [CGFloat]) -> [CGFloat] {
    let traits = UITraitCollection(
      preferredContentSizeCategory: UIContentSizeCategory(dynamicTypeSize))
    let size = UIFontMetrics(forTextStyle: .body).scaledValue(for: 17, compatibleWith: traits)
    let attributes: [NSAttributedString.Key: Any] = [
      .font: OkouTypography.font(ofSize: size, weight: .semibold)
    ]
    return table.words.indices.map { column in
      var widest: CGFloat = 0
      for word in table.words[column] {
        widest = max(widest, ceil((word as NSString).size(withAttributes: attributes).width))
      }
      let word = min(widest, MessageTableLayout.maximumMinimum)
      return max(word + MessageTableLayout.horizontalPadding * 2, chips[column])
    }
  }

  /// The widest inline code chip each column draws, with the cell's padding, or 0. A chip cannot
  /// wrap, so its column always keeps this width, as Web keeps unbreakable code whole and
  /// scrolls the table; a narrower cell would squeeze the chip's drawing. VoiceOver cells draw
  /// code as text.
  private func chipWidths() -> [CGFloat] {
    table.chips.map { codes -> CGFloat in
      guard !voiceOver, !codes.isEmpty else { return 0 }
      var widest: CGFloat = 0
      for code in codes {
        let metrics = OkouInlineCodeChip.Metrics(code: code, dynamicTypeSize: dynamicTypeSize)
        widest = max(widest, metrics.size.width)
      }
      return widest + MessageTableLayout.horizontalPadding * 2
    }
  }
}

/// A chip cell's prepared content. Lifted tables carry no local times, so only the chips differ
/// from `PreparedMessageParser`: a cell draws only the short spans as chips, and longer code
/// stays text that wraps in a narrow column.
private struct MessageTableCellParser: MarkupParser {
  let content: AttributedString

  func attributedString(for input: String) throws -> AttributedString {
    content.withInlineCodeChips(maximumLength: OkouInlineCodeChip.maximumTableLength)
  }
}

extension MessageTable.Alignment {
  fileprivate var text: TextAlignment {
    switch self {
    case .leading: .leading
    case .center: .center
    case .trailing: .trailing
    }
  }

  fileprivate var frame: SwiftUI.Alignment {
    switch self {
    case .leading: .leading
    case .center: .center
    case .trailing: .trailing
    }
  }
}

/// Lays out row backgrounds followed by the row-major cells. Column widths follow each column's
/// natural width; a table wider than its container shares up to 1.5 container widths in
/// proportion to how much each column would need beyond its minimum (its longest word or
/// chip), then scrolls. No column is narrower than its minimum unless its content is.
struct MessageTableLayout: Layout {
  static let horizontalPadding: CGFloat = 13
  static let verticalPadding: CGFloat = 6
  static let maximumMinimum: CGFloat = 160
  /// Before the scroll container reports its width, long columns stay readable.
  static let provisionalMaximum: CGFloat = 280

  let columns: Int
  let minimums: [CGFloat]
  /// Each column's widest chip with its padding, or 0. A column's natural width never falls
  /// below it, even when measured before a chip cell's text has arrived.
  let chips: [CGFloat]
  let containerWidth: CGFloat?

  struct Cache {
    var natural: [CGFloat]?
    var resolvedFor: CGFloat??
    var widths: [CGFloat] = []
    var heights: [CGFloat] = []
  }

  func makeCache(subviews: Subviews) -> Cache { Cache() }

  func updateCache(_ cache: inout Cache, subviews: Subviews) { cache = Cache() }

  func sizeThatFits(
    proposal: ProposedViewSize, subviews: Subviews, cache: inout Cache
  ) -> CGSize {
    resolve(subviews, cache: &cache)
    return CGSize(width: cache.widths.reduce(0, +), height: cache.heights.reduce(0, +))
  }

  func placeSubviews(
    in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Cache
  ) {
    resolve(subviews, cache: &cache)
    let rows = cache.heights.count
    let width = cache.widths.reduce(0, +)
    var y = bounds.minY
    for row in 0..<rows {
      let height = cache.heights[row]
      subviews[row].place(
        at: CGPoint(x: bounds.minX, y: y), anchor: .topLeading,
        proposal: ProposedViewSize(width: width, height: height))
      var x = bounds.minX
      for column in 0..<columns {
        let columnWidth = cache.widths[column]
        subviews[rows + row * columns + column].place(
          at: CGPoint(x: x, y: y), anchor: .topLeading,
          proposal: ProposedViewSize(width: columnWidth, height: height))
        x += columnWidth
      }
      y += height
    }
  }

  private func resolve(_ subviews: Subviews, cache: inout Cache) {
    guard columns > 0 else { return }
    let rows = subviews.count / (columns + 1)
    guard cache.resolvedFor != .some(containerWidth) || cache.heights.count != rows else {
      return
    }
    let natural =
      cache.natural
      ?? (0..<columns).map { column -> CGFloat in
        let chip = chips.indices.contains(column) ? chips[column] : 0
        return (0..<rows).reduce(chip) { widest, row in
          let size = subviews[rows + row * columns + column].sizeThatFits(.unspecified)
          return max(widest, ceil(size.width))
        }
      }
    cache.natural = natural
    let widths = Self.columnWidths(
      natural: natural, minimums: minimums, available: containerWidth)
    cache.widths = widths
    cache.heights = (0..<rows).map { row in
      (0..<columns).reduce(CGFloat(0)) { tallest, column in
        let size = subviews[rows + row * columns + column].sizeThatFits(
          ProposedViewSize(width: widths[column], height: nil))
        return max(tallest, ceil(size.height))
      }
    }
    cache.resolvedFor = .some(containerWidth)
  }

  static func columnWidths(
    natural: [CGFloat], minimums: [CGFloat], available: CGFloat?
  ) -> [CGFloat] {
    let floors = natural.indices.map { column in
      min(natural[column], minimums.indices.contains(column) ? minimums[column] : natural[column])
    }
    guard let available else {
      return natural.indices.map { column in
        max(min(natural[column], provisionalMaximum), floors[column])
      }
    }
    let total = natural.reduce(0, +)
    guard total > available else { return natural }
    let floorTotal = floors.reduce(0, +)
    let target = min(total, max(available * 1.5, floorTotal))
    let slack = natural.indices.map { natural[$0] - floors[$0] }
    let slackTotal = slack.reduce(0, +)
    guard slackTotal > 0, target > floorTotal else { return floors }
    let extra = target - floorTotal
    return natural.indices.map { column in
      floors[column] + (extra * slack[column] / slackTotal).rounded(.down)
    }
  }
}

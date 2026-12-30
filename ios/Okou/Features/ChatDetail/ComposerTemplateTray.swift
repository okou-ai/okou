import ChatData
import ChatDomain
import SwiftUI

/// The looks for the chosen task, above the composer of a new chat. One tap takes a cover and
/// folds the tray; the text field, its keyboard and a running recording are left alone. The
/// covers run out to the screen's edges.
struct ComposerTemplateTray: View {
  let source: ComposerTemplateSource
  let mode: ChatCreationOptions.Mode
  let isDisabled: Bool
  let choose: (ChatTemplate) -> Void
  let showAll: () -> Void
  @Environment(\.templateTrayIsCompact) private var isCompact
  @ScaledMetric(relativeTo: .footnote) private var nameHeight: CGFloat = 18

  /// A document stands tall enough in one row.
  private var rowCount: Int { isCompact || mode == .document ? 1 : 2 }
  private var coverHeight: CGFloat {
    switch mode {
    case .presentation, .website: OkouControl.templateCoverHeight
    case .image: isCompact ? OkouControl.templateSquareCompact : OkouControl.templateSquare
    case .document: isCompact ? OkouControl.templatePageCompact : OkouControl.templatePageHeight
    }
  }
  private var rows: [GridItem] {
    Array(
      repeating: GridItem(
        .fixed(coverHeight + OkouSpace.six + nameHeight), spacing: OkouSpace.md, alignment: .top),
      count: rowCount)
  }

  var body: some View {
    ComposerTemplateReader(source) { catalog in
      let items = catalog.own(mode) + catalog.official(mode)
      VStack(alignment: .leading, spacing: 0) {
        header(count: catalog.isLoading ? 0 : items.count)
        if items.isEmpty && catalog.hasFailed {
          failure
        } else {
          covers(catalog.isLoading ? [] : items)
        }
      }
      .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }
    .accessibilityElement(children: .contain)
    .accessibilityIdentifier("template-tray")
  }

  private func header(count: Int) -> some View {
    HStack(spacing: OkouSpace.sm) {
      Text(mode.trayTitle)
        .foregroundStyle(OkouColor.mutedForeground)
        .lineLimit(1)
        .minimumScaleFactor(0.75)
        .accessibilityAddTraits(.isHeader)
      Spacer(minLength: 0)
      if count > 0 {
        Button(action: showAll) {
          HStack(spacing: OkouSpace.xs) {
            Text("See all \(count)", tableName: "Templates").monospacedDigit()
            OkouIcon("chevron-right", size: OkouIconSize.inline)
          }
          .foregroundStyle(OkouColor.foreground)
          .fixedSize()
          .frame(minHeight: OkouControl.minimumTarget)
          .contentShape(Rectangle())
        }
        .okouPlainButtonStyle()
        .disabled(isDisabled)
      }
    }
    .font(.okou(.subheadline).weight(.medium))
    .frame(minHeight: OkouControl.minimumTarget)
    // Moves as one line while the keyboard and the rows change under it.
    .geometryGroup()
  }

  private func covers(_ items: [ChatTemplate]) -> some View {
    ScrollView(.horizontal) {
      LazyHGrid(rows: rows, spacing: OkouSpace.ten) {
        if items.isEmpty {
          ForEach(0..<rowCount * 4, id: \.self) { _ in placeholder }
        }
        ForEach(items) { item in
          Button {
            choose(item)
          } label: {
            TemplateTile(template: item).frame(width: coverHeight * mode.coverAspect)
          }
          .okouPlainButtonStyle()
          .accessibilityLabel(Text(verbatim: item.title))
          .accessibilityHint(Text("Uses this template for your message", tableName: "Templates"))
          .accessibilityIdentifier("template-\(item.id)")
        }
      }
      .padding(.horizontal, OkouControl.pageInset)
    }
    .scrollIndicators(.hidden)
    .scrollDisabled(items.isEmpty)
    .fixedSize(horizontal: false, vertical: true)
    .padding(.horizontal, -OkouControl.pageInset)
    .disabled(isDisabled)
    // Another task starts from its first cover.
    .id(mode)
  }

  private var placeholder: some View {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      OkouSkeletonBlock(
        width: coverHeight * mode.coverAspect, height: coverHeight, radius: OkouRadius.control)
      OkouSkeletonBlock(width: OkouSpace.hero * 2, height: OkouSpace.ten)
    }
    .okouShimmer()
    .accessibilityElement()
    .accessibilityLabel(Text("Loading templates", tableName: "Templates"))
  }

  private var failure: some View {
    OkouLoadErrorRow(
      message: String(
        localized: "Couldn’t load templates. You can still send, and Okou will choose a look.",
        table: "Templates")
    ) { source.retry() }
    .padding(.vertical, OkouSpace.xs)
  }
}

/// One template by its cover.
struct TemplateTile: View {
  let template: ChatTemplate
  var isSelected = false

  var body: some View {
    TemplateArtwork(
      url: template.cover, icon: template.symbol, isPrivate: template.isWorkspace
    ) { state in
      OkouCoverTile(
        title: template.title, cover: state, aspect: template.coverAspect, isSelected: isSelected)
    }
  }
}

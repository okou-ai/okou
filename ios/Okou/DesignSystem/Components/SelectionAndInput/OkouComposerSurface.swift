import SwiftUI

/// The catalog and chat share one surface without replacing the mounted editor on expansion.
struct OkouComposerSurface<
  Content: View, InlineAction: View, Leading: View, Trailing: View, BottomBar: View
>: View {
  let isExpanded: Bool
  let compactTrailingCount: Int
  let showsBottomBar: Bool
  let hasInlineTarget: Bool
  let bottomBar: BottomBar
  let content: Content
  let inlineAction: InlineAction
  let leading: Leading
  let trailing: Trailing

  init(
    isExpanded: Bool = false,
    compactTrailingCount: Int = 1,
    showsBottomBar: Bool = false,
    hasInlineTarget: Bool = false,
    @ViewBuilder content: () -> Content,
    @ViewBuilder inlineAction: () -> InlineAction = { EmptyView() },
    @ViewBuilder leading: () -> Leading,
    @ViewBuilder trailing: () -> Trailing,
    @ViewBuilder bottomBar: () -> BottomBar = { EmptyView() }
  ) {
    self.isExpanded = isExpanded
    self.compactTrailingCount = compactTrailingCount
    self.showsBottomBar = showsBottomBar
    self.hasInlineTarget = hasInlineTarget
    self.bottomBar = bottomBar()
    self.content = content()
    self.inlineAction = inlineAction()
    self.leading = leading()
    self.trailing = trailing()
  }

  private let actionSize = OkouControl.minimumTarget
  private var cornerRadius: CGFloat {
    isExpanded ? 28 : OkouControl.composerCompactHeight / 2
  }
  /// Each 44 pt action is centred on its corner's arc, so the toolbar is concentric with the
  /// surface: a control sits as far from the side as from the bottom, on both sides, and in
  /// the open composer `+` lines up with the text. Flush to the sides, `+` sat closer to the
  /// edge than the text, and send twice as close to the side as to the bottom.
  private var toolbarInset: CGFloat { cornerRadius - actionSize / 2 }
  private var textInset: CGFloat { toolbarInset + (actionSize - OkouIconSize.toolbar) / 2 }

  // The follow-up includes the hit area below its last line. Keep a gap before the toolbar.
  private var openBottom: CGFloat {
    hasInlineTarget ? toolbarInset + actionSize + OkouSpace.xs : 62
  }

  private var compactTrailingInset: CGFloat {
    CGFloat(compactTrailingCount) * (actionSize + OkouSpace.xs) + OkouSpace.xs
  }

  var body: some View {
    let leadingInset = isExpanded ? textInset : actionSize + OkouSpace.sm
    let trailingInset = isExpanded ? textInset : compactTrailingInset
    let horizontalInsets = leadingInset + trailingInset
    HStack(spacing: OkouSpace.xs) {
      // Compact text needs breathing room. The inline button already has a full-height hit target.
      content.padding(.vertical, isExpanded ? 0 : OkouSpace.six)
      inlineAction
    }
    // Measure the suggestion and Use at their destination width. Give that space
    // back outside the group so only the visible area moves past the toolbar.
    .padding(.trailing, horizontalInsets)
    .animation(nil, value: hasInlineTarget)
    .geometryGroup()
    .padding(.trailing, -horizontalInsets)
    .clipped()
    .padding(.leading, leadingInset)
    .padding(.trailing, trailingInset)
    .padding(.top, isExpanded ? 17 : 0)
    .padding(.bottom, isExpanded ? openBottom : 0)
    .frame(
      minHeight: isExpanded ? 116 : OkouControl.composerCompactHeight,
      alignment: isExpanded ? .topLeading : .leading
    )
    .glassEffect(.regular, in: RoundedRectangle(cornerRadius: cornerRadius))
    .overlay(alignment: isExpanded ? .bottomLeading : .leading) {
      if !showsBottomBar {
        leading.padding([.leading, .bottom], toolbarInset)
      }
    }
    .overlay(alignment: isExpanded ? .bottomTrailing : .trailing) {
      if showsBottomBar {
        bottomBar
          .padding(.horizontal, toolbarInset)
          .padding(.bottom, toolbarInset)
      } else {
        trailing
          .geometryGroup()
          .padding(.leading, isExpanded ? actionSize + OkouSpace.xs : 0)
          .padding([.trailing, .bottom], toolbarInset)
      }
    }
  }
}

/// The open composer's model control, beside the mic as Web's narrow composer draws it: the
/// model's company mark, or `cpu` for a model the catalog does not know, on the 44 pt toolbar
/// target. The name, effort and Fast belong to its VoiceOver value and the model sheet.
struct OkouComposerModelMark: View {
  enum Mark {
    /// Okou's own mark, for Auto and built-in models.
    case okou
    /// A company's mark asset, drawn edge to edge.
    case company(String)
    case icon(String)
  }

  let mark: Mark
  @ScaledMetric(relativeTo: .body) private var brandSize = OkouIconSize.toolbarMark

  var body: some View {
    Group {
      switch mark {
      case .okou:
        brand(OkouBrand.symbol, size: brandSize / OkouBrand.symbolArtworkRatio)
      case .company(let asset):
        brand(asset, size: brandSize)
      case .icon(let name):
        OkouIcon(name, size: OkouIconSize.toolbar)
      }
    }
    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
    .contentShape(Circle())
  }

  private func brand(_ asset: String, size: CGFloat) -> some View {
    Image(asset)
      .resizable()
      .renderingMode(.template)
      .scaledToFit()
      .frame(width: size, height: size)
      .accessibilityHidden(true)
  }
}

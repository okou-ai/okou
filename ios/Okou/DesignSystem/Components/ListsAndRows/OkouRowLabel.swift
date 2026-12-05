import SwiftUI

/// The title of a grouped-list row with a leading graphic (icon, partner logo, avatar,
/// workspace mark). Every graphic sits in the same 28 pt slot, so row text starts on one
/// edge across a sheet and across the app, whatever the graphic's own size. A card led by a
/// larger mark (the workspace in Settings) gives all its rows that mark's slot, so their text
/// still shares one edge. An optional detail line sits under the title in footnote supporting
/// text, as under the account name in Settings.
struct OkouRowLabel<Leading: View>: View {
  let title: Text
  let detail: Text?
  let leading: Leading
  @ScaledMetric(relativeTo: .body) private var slot = OkouControl.rowLeadingSlot

  init(
    _ title: Text, detail: Text? = nil, slot: CGFloat = OkouControl.rowLeadingSlot,
    @ViewBuilder leading: () -> Leading
  ) {
    self.title = title
    self.detail = detail
    self.leading = leading()
    _slot = ScaledMetric(wrappedValue: slot, relativeTo: .body)
  }

  var body: some View {
    HStack(spacing: OkouSpace.md) {
      leading
        .frame(width: slot, height: slot)
        .accessibilityHidden(true)
      if let detail {
        VStack(alignment: .leading, spacing: OkouSpace.one) {
          title
          detail
            .font(.okou(.footnote))
            .foregroundStyle(OkouColor.mutedForeground)
        }
      } else {
        title
      }
    }
  }
}

extension OkouRowLabel where Leading == OkouIcon {
  init(
    _ title: LocalizedStringKey, okouSymbol: String, slot: CGFloat = OkouControl.rowLeadingSlot
  ) {
    self.init(Text(title), slot: slot) { OkouIcon(okouSymbol, size: OkouIconSize.standard) }
  }
}

/// A grouped row with a trailing value, as in the system Settings app: the title keeps its one
/// line and the value yields, truncating in the middle, in body-size `trailingValue` grey,
/// the same as a value picker's. Without
/// this, a long value (an email address) squeezed the title onto two lines.
struct OkouValueRow<Label: View>: View {
  let label: Label
  let value: Text

  init(value: Text, @ViewBuilder label: () -> Label) {
    self.value = value
    self.label = label()
  }

  var body: some View {
    HStack(spacing: OkouSpace.md) {
      label
        .lineLimit(1)
        .layoutPriority(1)
      Spacer(minLength: OkouSpace.sm)
      value
        .font(.okou(.body))
        .foregroundStyle(OkouColor.trailingValue)
        .lineLimit(1)
        .truncationMode(.middle)
    }
  }
}

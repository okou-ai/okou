import SwiftUI

/// The small panel over something shown full screen (a template): what it is, what can be
/// changed about it, and its one action. The picture runs on behind it and around its edges, so
/// it is glass that holds the page's own background, as `OkouGlassControl` does over a scene.
struct OkouFloatingPanel<Content: View>: View {
  let title: Text
  let detail: Text
  @ViewBuilder let content: () -> Content

  var body: some View {
    let shape = RoundedRectangle(cornerRadius: OkouRadius.sheet, style: .continuous)
    VStack(alignment: .leading, spacing: OkouSpace.ten) {
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        title
          .font(.okou(.body).weight(.semibold))
          .foregroundStyle(OkouColor.foreground)
          .accessibilityAddTraits(.isHeader)
        detail
          .font(.okou(.footnote)).monospacedDigit()
          .foregroundStyle(OkouColor.mutedForeground)
      }
      .lineLimit(1)
      .padding(.horizontal, OkouSpace.xs)
      content()
    }
    .padding(OkouSpace.md)
    .frame(maxWidth: OkouControl.floatingPanelWidth)
    .background(OkouColor.background.opacity(OkouGlassControl.sceneVeil), in: shape)
    .glassEffect(.regular, in: shape)
    .padding(.horizontal, OkouSpace.md)
    .padding(.bottom, OkouSpace.sm)
  }
}

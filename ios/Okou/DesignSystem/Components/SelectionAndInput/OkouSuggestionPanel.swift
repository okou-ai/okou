import SwiftUI

struct OkouSuggestionHeader: View {
  let title: LocalizedStringKey
  let dismissLabel: LocalizedStringKey
  let dismissIdentifier: String
  let dismiss: () -> Void

  var body: some View {
    HStack(spacing: 0) {
      Text(title)
        .font(.okou(.footnote).weight(.medium))
        .foregroundStyle(OkouColor.mutedForeground)
        .accessibilityAddTraits(.isHeader)
      Spacer(minLength: OkouSpace.sm)
      Button(action: dismiss) {
        OkouIcon("x", size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.mutedForeground)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          .contentShape(Rectangle())
      }
      .okouPlainButtonStyle(.circle)
      .accessibilityLabel(dismissLabel)
      .accessibilityIdentifier(dismissIdentifier)
    }
    .padding(.leading, OkouSpace.lg)
    .fixedSize(horizontal: false, vertical: true)
  }
}

/// Shared chrome for suggestions anchored above an editor. The editor retains focus.
struct OkouSuggestionPanel<Content: View>: View {
  let availableHeight: CGFloat
  var header: OkouSuggestionHeader?
  @ViewBuilder let content: (CGFloat) -> Content

  @State private var headerHeight = OkouControl.minimumTarget

  var body: some View {
    let contentHeight = max(0, availableHeight - (header == nil ? 0 : headerHeight))
    VStack(alignment: .leading, spacing: 0) {
      if let header {
        header.onGeometryChange(for: CGFloat.self) {
          $0.size.height
        } action: {
          headerHeight = $0
        }
      }
      content(contentHeight)
        .frame(maxHeight: contentHeight, alignment: .top)
        .clipped()
    }
    .frame(maxHeight: availableHeight, alignment: .top)
    .fixedSize(horizontal: false, vertical: true)
    .modifier(OkouFloatingPanelStyle())
  }
}

/// A text-first candidate; absent metadata leaves the complete width to its title.
struct OkouSuggestionRow: View {
  let title: String
  var detail: String?
  var command: String?

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.two) {
      HStack(alignment: .firstTextBaseline, spacing: OkouSpace.sm) {
        Text(verbatim: title)
          .font(.okou(.body))
          .foregroundStyle(OkouColor.foreground)
          .lineLimit(command == nil ? 2 : 1)
          .frame(maxWidth: .infinity, alignment: .leading)
        if let command {
          Text(verbatim: command)
            .font(.okou(.caption, design: .monospaced))
            .foregroundStyle(OkouColor.mutedForeground)
            .lineLimit(1)
            .truncationMode(.middle)
        }
      }
      if let detail, !detail.isEmpty {
        Text(verbatim: detail)
          .font(.okou(.footnote))
          .foregroundStyle(OkouColor.mutedForeground)
          .lineLimit(1)
      }
    }
    .frame(
      minHeight: detail?.isEmpty == false ? OkouControl.minimumTarget : OkouSpace.xxxl,
      alignment: .leading)
  }
}

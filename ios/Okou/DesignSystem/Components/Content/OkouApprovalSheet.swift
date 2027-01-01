import SwiftUI

/// Shared native sheet container for chat approval and action cards (Scheme A):
/// inset-grouped List, trailing close button, and a pinned concentric capsule action dock.
struct OkouApprovalSheet<Content: View, Footer: View>: View {
  let title: String
  var detents: Set<PresentationDetent> = [.medium, .large]
  var dismissDisabled = false
  @ViewBuilder let content: () -> Content
  @ViewBuilder let footer: () -> Footer
  @Environment(\.dismiss) private var dismiss

  var body: some View {
    NavigationStack {
      List {
        content()
      }
      .okouGroupedBackground()
      .listSectionSpacing(OkouSpace.lg)
      .safeAreaInset(edge: .bottom, spacing: 0) {
        OkouSheetActionDock {
          footer()
        }
      }
      .navigationTitle(title)
      .navigationBarTitleDisplayMode(.inline)
      .toolbar { OkouCloseToolbarItem(isDisabled: dismissDisabled) { dismiss() } }
    }
    .interactiveDismissDisabled(dismissDisabled)
    .presentationDetents(detents)
    .presentationDragIndicator(.visible)
    .okouSheetBackground()
  }
}

/// Pinned bottom footer for approval sheets with inset spacing concentric with iOS 26 sheet corners.
struct OkouSheetActionDock<Content: View>: View {
  @ViewBuilder let content: () -> Content

  var body: some View {
    VStack(spacing: OkouSpace.sm) {
      content()
    }
    .frame(maxWidth: .infinity)
    .padding(.horizontal, OkouSpace.lg)
    .padding(.top, OkouSpace.md)
    .padding(.bottom, OkouSpace.lg)
    .background(OkouGroupedColor.background)
    .overlay(alignment: .top) { Divider() }
  }
}

/// A key-value row inside an approval sheet's grouped section that wraps long values cleanly
/// instead of clipping them with ellipses.
struct OkouApprovalDetailRow: View {
  let title: LocalizedStringKey
  let value: String
  var monospaced = false

  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: OkouSpace.md) {
      Text(title)
        .font(.okou(.body))
        .foregroundStyle(OkouColor.foreground)
        .lineLimit(1)
        .layoutPriority(1)
      Spacer(minLength: OkouSpace.sm)
      Text(verbatim: value)
        .font(monospaced ? .okou(.footnote, design: .monospaced) : .okou(.body))
        .foregroundStyle(OkouColor.trailingValue)
        .multilineTextAlignment(.trailing)
        .fixedSize(horizontal: false, vertical: true)
        .textSelection(.enabled)
    }
    .accessibilityElement(children: .combine)
  }
}

/// Quiet external link row inside a grouped approval sheet.
struct OkouApprovalLinkRow: View {
  let title: LocalizedStringKey
  let destination: URL

  var body: some View {
    Link(destination: destination) {
      HStack(spacing: OkouSpace.sm) {
        Text(title)
          .font(.okou(.body).weight(.medium))
          .foregroundStyle(OkouColor.foreground)
        Spacer(minLength: OkouSpace.sm)
        OkouIcon("arrow-up-right", size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.trailingValue)
          .accessibilityHidden(true)
      }
      .contentShape(Rectangle())
    }
  }
}

/// Prominent status banner row inside a grouped approval sheet.
struct OkouApprovalStatusRow: View {
  enum Tone { case success, warning, destructive, muted }

  let message: String
  let icon: String
  var tone: Tone = .muted

  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: OkouSpace.sm) {
      OkouLineIcon(icon, font: .okou(.subheadline), size: OkouIconSize.inline)
        .foregroundStyle(color)
        .accessibilityHidden(true)
      Text(verbatim: message)
        .font(.okou(.subheadline).weight(.medium))
        .foregroundStyle(color)
        .textSelection(.enabled)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
  }

  private var color: Color {
    switch tone {
    case .success: OkouStatusColor.success
    case .warning: OkouStatusColor.warning
    case .destructive: OkouColor.destructive
    case .muted: OkouColor.mutedForeground
    }
  }
}

import AppKit
import OkouCore
import SwiftUI

@MainActor
final class ApprovalPanelViewModel: ObservableObject {
  @Published var view: DesktopApprovalView?
  @Published var catalogs: [String: DesktopApprovalPermissionCatalog] = [:]
  @Published var selectedDuration: String?
  @Published var submitting = false
  @Published var errorMessage: String?
  @Published var queueIndex = 0
  @Published var queueCount = 1

  var onSelectPrevious: (() -> Void)?
  var onSelectNext: (() -> Void)?
  var onOpenChat: ((String) -> Void)?
  var onOpenReview: ((String) -> Void)?
  var onDismiss: (() -> Void)?
  var onApprove: ((String, String?) -> Void)?
  var onDeny: ((String) -> Void)?
  var onOpenHandoff: ((String) -> Void)?
  var onContinue: ((String) -> Void)?
  var onLayoutChanged: (() -> Void)?

  var effectiveDuration: String? {
    guard let durations = view?.approveOption?.durations, !durations.isEmpty else { return nil }
    if let selectedDuration, durations.contains(selectedDuration) { return selectedDuration }
    return durations[0]
  }
}

/// Borderless, translucent, non-activating macOS HUD panel anchored at the top-right
/// of the active screen. Never steals focus from foreground applications when shown.
@MainActor
final class ApprovalFloatingPanel: NSPanel {
  private static let panelWidth: CGFloat = 380
  private static let minHeight: CGFloat = 104
  private static let maxHeight: CGFloat = 520
  private static let screenMargin: CGFloat = 16

  private let viewModel: ApprovalPanelViewModel
  private let hostingView: NSHostingView<ApprovalPanelView>
  private var pinnedTopRight: NSPoint?

  init(viewModel: ApprovalPanelViewModel) {
    self.viewModel = viewModel
    let rootView = ApprovalPanelView(model: viewModel)
    hostingView = NSHostingView(rootView: rootView)
    super.init(
      contentRect: NSRect(x: 0, y: 0, width: Self.panelWidth, height: 156),
      styleMask: [.borderless, .nonactivatingPanel],
      backing: .buffered,
      defer: false)
    isFloatingPanel = true
    title = "Okou Approval"
    level = .floating
    hidesOnDeactivate = false
    isReleasedWhenClosed = false
    isMovableByWindowBackground = true
    backgroundColor = .clear
    isOpaque = false
    hasShadow = true
    collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .transient]

    let visualEffect = NSVisualEffectView()
    visualEffect.material = .popover
    visualEffect.blendingMode = .behindWindow
    visualEffect.state = .active
    visualEffect.wantsLayer = true
    visualEffect.layer?.cornerRadius = 16
    visualEffect.layer?.cornerCurve = .continuous
    visualEffect.layer?.masksToBounds = true

    hostingView.translatesAutoresizingMaskIntoConstraints = false
    visualEffect.addSubview(hostingView)
    NSLayoutConstraint.activate([
      hostingView.leadingAnchor.constraint(equalTo: visualEffect.leadingAnchor),
      hostingView.trailingAnchor.constraint(equalTo: visualEffect.trailingAnchor),
      hostingView.topAnchor.constraint(equalTo: visualEffect.topAnchor),
      hostingView.bottomAnchor.constraint(equalTo: visualEffect.bottomAnchor),
    ])
    contentView = visualEffect
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { return nil }

  override var canBecomeKey: Bool { true }
  override var canBecomeMain: Bool { false }

  override func cancelOperation(_ sender: Any?) {
    viewModel.onDismiss?()
  }

  func showNonActivating() {
    resizeToFit(resetPosition: !isVisible)
    orderFrontRegardless()
  }

  func resizeToFit(resetPosition: Bool = false) {
    hostingView.layoutSubtreeIfNeeded()
    let measured = hostingView.fittingSize.height
    let targetHeight = min(Self.maxHeight, max(Self.minHeight, ceil(measured)))
    let targetSize = NSSize(width: Self.panelWidth, height: targetHeight)

    if resetPosition || pinnedTopRight == nil {
      let screen = NSScreen.main ?? NSScreen.screens.first
      let visible = screen?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
      let topRight = NSPoint(
        x: visible.maxX - Self.screenMargin,
        y: visible.maxY - Self.screenMargin)
      pinnedTopRight = topRight
      let origin = NSPoint(x: topRight.x - targetSize.width, y: topRight.y - targetSize.height)
      setFrame(NSRect(origin: origin, size: targetSize), display: true, animate: false)
    } else {
      // Preserve the current top-right corner when content grows or shrinks.
      let topY = frame.maxY
      let rightX = frame.maxX
      let origin = NSPoint(x: rightX - targetSize.width, y: topY - targetSize.height)
      setFrame(NSRect(origin: origin, size: targetSize), display: true, animate: true)
    }
    invalidateShadow()
  }

  func dismissPanel() {
    orderOut(nil)
    pinnedTopRight = nil
  }
}

private struct ApprovalPanelView: View {
  @ObservedObject var model: ApprovalPanelViewModel
  @State private var hoveringClose = false
  @State private var hoveringOpen = false

  var body: some View {
    VStack(alignment: .leading, spacing: 11) {
      if let view = model.view {
        let singleSummary = singlePermissionSummary(for: view)
        header(for: view, summaryTitle: singleSummary?.serviceLabel)
        if let summary = singleSummary, view.status == "pending" {
          VStack(alignment: .leading, spacing: 2) {
            Text(summary.explanation)
              .font(.system(size: 12.5, weight: .medium))
              .foregroundStyle(.primary)
              .fixedSize(horizontal: false, vertical: true)
            Text(view.dialog.title)
              .font(.system(size: 11.5))
              .foregroundStyle(.secondary)
              .fixedSize(horizontal: false, vertical: true)
          }
        }
        if !view.dialog.description.isEmpty && view.status == "pending" {
          Text(view.dialog.description)
            .font(.system(size: 12.5))
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
            .lineSpacing(1.5)
        }
        if !view.dialog.details.isEmpty || !view.dialog.groups.isEmpty {
          scopeSection(for: view)
        }
        if let error = model.errorMessage {
          HStack(alignment: .firstTextBaseline, spacing: 6) {
            Image(systemName: "exclamationmark.triangle.fill")
              .font(.system(size: 11))
              .foregroundStyle(.orange)
            Text(error)
              .font(.system(size: 12))
              .foregroundStyle(.primary)
              .fixedSize(horizontal: false, vertical: true)
          }
          .padding(.horizontal, 10)
          .padding(.vertical, 7)
          .frame(maxWidth: .infinity, alignment: .leading)
          .background(
            Color.orange.opacity(0.12),
            in: RoundedRectangle(cornerRadius: 8, style: .continuous))
        }
        footer(for: view)
      }
    }
    .padding(.horizontal, 16)
    .padding(.vertical, 14)
    .frame(width: 380, alignment: .leading)
    .background(Color(nsColor: .windowBackgroundColor).opacity(0.62))
    .overlay(
      RoundedRectangle(cornerRadius: 16, style: .continuous)
        .strokeBorder(Color.primary.opacity(0.14), lineWidth: 0.5)
    )
    .onChange(of: model.view) { _, _ in model.onLayoutChanged?() }
    .onChange(of: model.catalogs) { _, _ in model.onLayoutChanged?() }
    .onChange(of: model.errorMessage) { _, _ in model.onLayoutChanged?() }
  }

  private struct SinglePermissionSummary {
    let serviceLabel: String
    let explanation: String
  }

  private func singlePermissionSummary(for view: DesktopApprovalView) -> SinglePermissionSummary? {
    guard view.permissions.count == 1,
      let item = view.permissions.first,
      !view.dialog.groups.contains(where: { $0.icon == "connector" }),
      let catalog = model.catalogs[item.slug],
      let explanation = catalog.explanation(for: item.name)
    else { return nil }
    return SinglePermissionSummary(serviceLabel: catalog.label, explanation: explanation)
  }

  private func header(for view: DesktopApprovalView, summaryTitle: String?) -> some View {
    HStack(alignment: .top, spacing: 10) {
      ZStack {
        RoundedRectangle(cornerRadius: 8, style: .continuous)
          .fill(iconTint(for: view).opacity(0.14))
        Image(systemName: symbolName(for: view))
          .font(.system(size: 13.5, weight: .semibold))
          .foregroundStyle(iconTint(for: view))
      }
      .frame(width: 30, height: 30)
      .padding(.top, 1)

      VStack(alignment: .leading, spacing: 2) {
        HStack(spacing: 6) {
          Text("Okou")
            .font(.system(size: 11, weight: .medium))
            .foregroundStyle(.secondary)
          if model.queueCount > 1 {
            HStack(spacing: 3) {
              Button {
                model.onSelectPrevious?()
              } label: {
                Image(systemName: "chevron.left")
                  .font(.system(size: 9, weight: .semibold))
              }
              .buttonStyle(.plain)
              .disabled(model.queueIndex <= 0)

              Text("\(model.queueIndex + 1)/\(model.queueCount)")
                .font(.system(size: 10.5, weight: .medium).monospacedDigit())
                .foregroundStyle(.secondary)

              Button {
                model.onSelectNext?()
              } label: {
                Image(systemName: "chevron.right")
                  .font(.system(size: 9, weight: .semibold))
              }
              .buttonStyle(.plain)
              .disabled(model.queueIndex >= model.queueCount - 1)
            }
            .padding(.horizontal, 6)
            .padding(.vertical, 1.5)
            .background(
              Color.primary.opacity(0.06),
              in: Capsule(style: .continuous))
          }
        }

        Text(summaryTitle ?? view.dialog.title)
          .font(.system(size: 13.5, weight: .semibold))
          .foregroundStyle(.primary)
          .fixedSize(horizontal: false, vertical: true)
      }
      .frame(maxWidth: .infinity, alignment: .leading)

      HStack(spacing: 4) {
        Button {
          if let threadId = view.threadId {
            model.onOpenChat?(threadId)
          } else {
            model.onOpenReview?(view.actionId)
          }
        } label: {
          Image(systemName: "arrow.up.right")
            .font(.system(size: 10.5, weight: .semibold))
            .foregroundStyle(hoveringOpen ? .primary : .secondary)
            .frame(width: 22, height: 22)
            .background(
              hoveringOpen ? Color.primary.opacity(0.08) : Color.clear,
              in: Circle())
        }
        .buttonStyle(.plain)
        .help(view.threadId != nil ? "Open chat" : "Open in Okou")
        .accessibilityLabel(view.threadId != nil ? "Open chat" : "Open in Okou")
        .onHover { hoveringOpen = $0 }

        Button {
          model.onDismiss?()
        } label: {
          Image(systemName: "xmark")
            .font(.system(size: 10.5, weight: .semibold))
            .foregroundStyle(hoveringClose ? .primary : .secondary)
            .frame(width: 22, height: 22)
            .background(
              hoveringClose ? Color.primary.opacity(0.08) : Color.clear,
              in: Circle())
        }
        .buttonStyle(.plain)
        .help("Dismiss")
        .accessibilityLabel("Dismiss")
        .onHover { hoveringClose = $0 }
      }
    }
  }

  private func scopeSection(for view: DesktopApprovalView) -> some View {
    let estimatedRows =
      view.dialog.details.count
      + view.dialog.groups.reduce(0) { $0 + 1 + max(1, $1.previewCount) }
    let stack = VStack(alignment: .leading, spacing: 8) {
      if !view.dialog.details.isEmpty {
        VStack(alignment: .leading, spacing: 0) {
          ForEach(Array(view.dialog.details.enumerated()), id: \.offset) { index, detail in
            if index > 0 { Divider().opacity(0.45) }
            Text(detail)
              .font(.system(size: 12).monospacedDigit())
              .foregroundStyle(.primary)
              .fixedSize(horizontal: false, vertical: true)
              .padding(.horizontal, 10)
              .padding(.vertical, 6.5)
          }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
          Color(nsColor: .controlBackgroundColor).opacity(0.72),
          in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(
          RoundedRectangle(cornerRadius: 10, style: .continuous)
            .strokeBorder(Color.primary.opacity(0.09), lineWidth: 0.5))
      }

      if !view.dialog.groups.isEmpty {
        VStack(alignment: .leading, spacing: 7) {
          ForEach(Array(view.dialog.groups.enumerated()), id: \.offset) { index, group in
            ApprovalDetailGroupView(
              group: group,
              catalog: group.icon == "connector" ? model.catalogs[group.title] : nil,
              onToggleLayout: { model.onLayoutChanged?() }
            )
            .id("\(view.actionId)-group-\(index)")
          }
        }
      }
    }

    return Group {
      if estimatedRows > 6 || view.dialog.groups.count > 2 {
        ScrollView {
          stack
        }
        .frame(maxHeight: 280)
      } else {
        stack
      }
    }
  }

  @ViewBuilder
  private func footer(for view: DesktopApprovalView) -> some View {
    if view.status != "pending" {
      resolvedRow(for: view)
    } else if view.supportsDirectDecision {
      HStack(spacing: 8) {
        if view.canDeny {
          Button("Deny") {
            model.onDeny?(view.actionId)
          }
          .buttonStyle(.bordered)
          .controlSize(.regular)
          .disabled(model.submitting)
        }
        Spacer(minLength: 0)
        allowControl(for: view)
      }
      .padding(.top, 2)
    } else if view.supportsOpenHandoff {
      HStack(spacing: 8) {
        if view.canDeny {
          Button("Deny") {
            model.onDeny?(view.actionId)
          }
          .buttonStyle(.bordered)
          .controlSize(.regular)
          .disabled(model.submitting)
        }
        Spacer(minLength: 0)
        Button {
          model.onOpenHandoff?(view.actionId)
        } label: {
          if model.submitting {
            ProgressView().controlSize(.small)
          } else {
            Text("Continue in browser")
          }
        }
        .buttonStyle(ProminentPanelButtonStyle())
        .disabled(model.submitting)
      }
      .padding(.top, 2)
    } else if view.supportsContinue {
      HStack(spacing: 8) {
        if view.canDeny {
          Button("Deny") {
            model.onDeny?(view.actionId)
          }
          .buttonStyle(.bordered)
          .controlSize(.regular)
          .disabled(model.submitting)
        }
        Spacer(minLength: 0)
        Button {
          model.onContinue?(view.actionId)
        } label: {
          if model.submitting {
            ProgressView().controlSize(.small)
          } else {
            Text("Continue")
          }
        }
        .buttonStyle(ProminentPanelButtonStyle())
        .disabled(model.submitting)
      }
      .padding(.top, 2)
    } else {
      HStack(spacing: 8) {
        if view.canDeny {
          Button("Deny") {
            model.onDeny?(view.actionId)
          }
          .buttonStyle(.bordered)
          .controlSize(.regular)
          .disabled(model.submitting)
        }
        Spacer(minLength: 0)
        Button("Review in Okou") {
          model.onOpenReview?(view.actionId)
        }
        .buttonStyle(ProminentPanelButtonStyle())
        .disabled(model.submitting)
      }
      .padding(.top, 2)
    }
  }

  @ViewBuilder
  private func allowControl(for view: DesktopApprovalView) -> some View {
    let durations = view.approveOption?.durations ?? []
    let chosen = model.effectiveDuration
    if let chosen, durations.count > 1 {
      HStack(spacing: 6) {
        Menu(DesktopApprovalDurationLabel.menuTitle(for: chosen)) {
          ForEach(durations, id: \.self) { option in
            Button {
              model.selectedDuration = option
            } label: {
              if option == chosen {
                Label(DesktopApprovalDurationLabel.menuTitle(for: option), systemImage: "checkmark")
              } else {
                Text(DesktopApprovalDurationLabel.menuTitle(for: option))
              }
            }
          }
        }
        .controlSize(.regular)
        .fixedSize()
        .disabled(model.submitting)
        .accessibilityLabel("Access duration")
        .help("Choose access duration")

        Button {
          model.onApprove?(view.actionId, chosen)
        } label: {
          if model.submitting {
            ProgressView().controlSize(.small)
          } else {
            Text("Allow")
          }
        }
        .buttonStyle(ProminentPanelButtonStyle())
        .disabled(model.submitting)
      }
    } else {
      let title: String =
        if let chosen {
          DesktopApprovalDurationLabel.buttonTitle(for: chosen)
        } else if view.actionType == "subscription.reset" {
          "Use 1 reset credit"
        } else {
          "Allow"
        }
      Button {
        model.onApprove?(view.actionId, chosen)
      } label: {
        if model.submitting {
          ProgressView().controlSize(.small)
        } else {
          Text(title)
        }
      }
      .buttonStyle(ProminentPanelButtonStyle())
      .disabled(model.submitting)
    }
  }

  private func resolvedRow(for view: DesktopApprovalView) -> some View {
    let (label, icon, tint): (String, String, Color) = switch view.status {
    case "approved": ("Approved", "checkmark.circle.fill", .green)
    case "completed": ("Completed", "checkmark.circle.fill", .green)
    case "denied": ("Denied", "xmark.circle.fill", .secondary)
    case "expired": ("Expired", "hourglass", .secondary)
    default: ("Cancelled", "xmark.circle.fill", .secondary)
    }
    return HStack(spacing: 6) {
      Image(systemName: icon)
        .font(.system(size: 13))
        .foregroundStyle(tint)
      Text(view.continued ? "\(label) · Task queued" : label)
        .font(.system(size: 12.5, weight: .medium))
        .foregroundStyle(.secondary)
      Spacer()
    }
    .padding(.top, 2)
  }

  private func symbolName(for view: DesktopApprovalView) -> String {
    switch view.status {
    case "approved", "completed": return "checkmark.circle.fill"
    case "denied", "cancelled": return "xmark.circle.fill"
    case "expired": return "hourglass"
    default: break
    }
    switch view.actionType {
    case "remote.access": return "desktopcomputer"
    case "connector.account", "connector.permission", "connector.authorize", "connector.connect":
      return "key.fill"
    case "email.review", "gmail.attachment", "gmail.trigger": return "envelope.fill"
    case "wallet.approval", "wallet.connect": return "creditcard.fill"
    case "drive.upload", "google.workspace": return "doc.fill"
    default: return "checkmark.shield.fill"
    }
  }

  private func iconTint(for view: DesktopApprovalView) -> Color {
    switch view.status {
    case "approved", "completed": return .green
    case "denied", "cancelled", "expired": return .secondary
    default: return .accentColor
    }
  }
}

/// Native macOS renderer for the approval `DetailGroup` DSL, honoring
/// semantic icons, `previewCount` collapsible disclosure, and connector
/// permission catalog descriptions.
private struct ApprovalDetailGroupView: View {
  let group: DesktopApprovalGroup
  let catalog: DesktopApprovalPermissionCatalog?
  let onToggleLayout: () -> Void

  @State private var expanded: Bool
  @State private var showAll = false

  init(
    group: DesktopApprovalGroup,
    catalog: DesktopApprovalPermissionCatalog?,
    onToggleLayout: @escaping () -> Void
  ) {
    self.group = group
    self.catalog = catalog
    self.onToggleLayout = onToggleLayout
    _expanded = State(initialValue: group.previewCount > 0)
  }

  var body: some View {
    let previewLimit = group.previewCount > 0 ? group.previewCount : group.items.count
    let visibleCount = showAll ? group.items.count : min(previewLimit, group.items.count)
    let remaining = group.items.count - previewLimit

    VStack(alignment: .leading, spacing: 0) {
      Button {
        expanded.toggle()
        onToggleLayout()
      } label: {
        HStack(alignment: .top, spacing: 8) {
          if let symbol = Self.symbol(for: group.icon) {
            Image(systemName: symbol)
              .font(.system(size: 11.5, weight: .medium))
              .foregroundStyle(.secondary)
              .frame(width: 14, alignment: .center)
              .padding(.top, 1.5)
          }
          VStack(alignment: .leading, spacing: 1.5) {
            Text(catalog?.label ?? group.title)
              .font(.system(size: 12, weight: .semibold))
              .foregroundStyle(.primary)
              .fixedSize(horizontal: false, vertical: true)
            if let desc = group.description, !desc.isEmpty {
              Text(desc)
                .font(.system(size: 11))
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
            }
          }
          .frame(maxWidth: .infinity, alignment: .leading)

          if !expanded && group.items.count > 0 {
            Text("\(group.items.count)")
              .font(.system(size: 10.5, weight: .medium).monospacedDigit())
              .foregroundStyle(.secondary)
              .padding(.horizontal, 5.5)
              .padding(.vertical, 1)
              .background(Color.primary.opacity(0.06), in: Capsule(style: .continuous))
          }

          Image(systemName: "chevron.down")
            .font(.system(size: 9.5, weight: .semibold))
            .foregroundStyle(.secondary)
            .rotationEffect(.degrees(expanded ? 180 : 0))
            .padding(.top, 3)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .contentShape(Rectangle())
      }
      .buttonStyle(.plain)

      if expanded {
        Divider().opacity(0.45).padding(.horizontal, 10)
        VStack(alignment: .leading, spacing: 6) {
          ForEach(Array(group.items.prefix(visibleCount).enumerated()), id: \.offset) { _, item in
            itemRow(item)
          }
          if remaining > 0 {
            Button {
              showAll.toggle()
              onToggleLayout()
            } label: {
              HStack(spacing: 4) {
                Text(showAll ? "Show less" : "Show more (+\(remaining))")
                  .font(.system(size: 11, weight: .medium))
                Image(systemName: "chevron.down")
                  .font(.system(size: 8.5, weight: .semibold))
                  .rotationEffect(.degrees(showAll ? 180 : 0))
              }
              .foregroundStyle(.secondary)
              .padding(.top, 2)
            }
            .buttonStyle(.plain)
          }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 7)
      }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
    .background(
      Color(nsColor: .controlBackgroundColor).opacity(0.72),
      in: RoundedRectangle(cornerRadius: 10, style: .continuous))
    .overlay(
      RoundedRectangle(cornerRadius: 10, style: .continuous)
        .strokeBorder(Color.primary.opacity(0.09), lineWidth: 0.5))
  }

  private func itemRow(_ item: DesktopApprovalGroupItem) -> some View {
    let explanation =
      (item.description == nil || item.description?.isEmpty == true)
      ? catalog?.explanation(for: item.label)
      : nil
    return HStack(alignment: .top, spacing: 7) {
      if let symbol = Self.symbol(for: item.icon) {
        Image(systemName: symbol)
          .font(.system(size: 11))
          .foregroundStyle(.secondary)
          .frame(width: 14, alignment: .center)
          .padding(.top, 2)
      } else {
        Circle()
          .fill(Color.secondary.opacity(0.45))
          .frame(width: 4, height: 4)
          .padding(.top, 6)
          .padding(.horizontal, 5)
      }
      VStack(alignment: .leading, spacing: 1.5) {
        if let explanation {
          Text(explanation)
            .font(.system(size: 12))
            .foregroundStyle(.primary)
            .fixedSize(horizontal: false, vertical: true)
          Text(item.label)
            .font(.system(size: 10.5, design: .monospaced))
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
        } else {
          Text(item.label)
            .font(.system(size: 12).monospacedDigit())
            .foregroundStyle(.primary)
            .fixedSize(horizontal: false, vertical: true)
        }
        if let desc = item.description, !desc.isEmpty {
          Text(desc)
            .font(.system(size: 11))
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
        }
      }
      .frame(maxWidth: .infinity, alignment: .leading)
    }
  }

  private static func symbol(for icon: String?) -> String? {
    switch icon {
    case "terminal": return "terminal"
    case "monitor": return "display"
    case "server": return "server.rack"
    case "network": return "network"
    case "connector": return "link"
    case "phone": return "iphone"
    case "file": return "doc"
    default: return nil
    }
  }
}

/// Keeps the primary action visually prominent even while the floating panel
/// remains non-activating (unfocused) above another foreground app.
private struct ProminentPanelButtonStyle: ButtonStyle {
  @Environment(\.isEnabled) private var isEnabled

  func makeBody(configuration: Configuration) -> some View {
    configuration.label
      .font(.system(size: 13, weight: .medium))
      .foregroundStyle(.white)
      .padding(.horizontal, 12)
      .frame(minHeight: 24)
      .background(
        Color.accentColor.opacity(!isEnabled ? 0.45 : (configuration.isPressed ? 0.82 : 1.0)),
        in: RoundedRectangle(cornerRadius: 6, style: .continuous))
  }
}

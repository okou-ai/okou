import ChatData
import SwiftUI

struct ChatApprovalCard: View {
  let api: ChatActionClient
  let url: URL
  let loadsState: Bool
  let approvals: ApprovalCardRegistry
  @Environment(\.scenePhase) private var scenePhase
  @State private var icon: ChatConnectorConfirmationIcon?
  @ScaledMetric(relativeTo: .body) private var side = OkouIconSize.inline
  @State private var view: ChatActionView?
  @State private var selected: String?
  @State private var presented = false
  @State private var busy = false
  @State private var errorMessage: String?

  private var status: String {
    if let errorMessage { return errorMessage }
    guard let view else { return String(localized: "Loading request…") }
    if view.continued { return String(localized: "Chat continued") }
    switch view.status {
    case "pending": return view.dialog.description
    case "approved": return String(localized: "Approved")
    case "denied": return String(localized: "Denied")
    case "expired": return String(localized: "Expired")
    case "completed":
      return view.isConnectorAuthorization
        ? String(localized: "Connected") : String(localized: "Completed")
    default: return String(localized: "Cancelled")
    }
  }

  @ViewBuilder private var connectorMark: some View {
    if case .catalog(let catalog) = icon {
      ConnectorLogo(icon: catalog, fallback: "link", pointSize: OkouIconSize.inline)
    } else if case .customPNG(let bytes) = icon, let image = UIImage(data: bytes) {
      Image(uiImage: image).renderingMode(.original).resizable().scaledToFit()
        .frame(width: side, height: side)
    } else {
      OkouIcon("link", size: OkouIconSize.inline)
    }
  }

  var body: some View {
    Group {
      if let mail = view?.mailReview {
        switch mail {
        case .draft(let id):
          MailDraftCard(store: approvals.mailDraft(id), loadsState: loadsState)
        case .batch(let id):
          MailDraftBatchEntry(
            action: ChatMailDraftBatchAction(batchID: id, url: url),
            approvals: approvals, loadsState: loadsState)
        }
      } else if let view, view.isConnectorAuthorization {
        if view.status == "pending" {
          Link(destination: url) {
            ChatCardSummary(
              title: String(localized: "Connect account"), icon: connectorMark,
              subtitle: nil, status: String(localized: "Connect"))
          }
          .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
        } else {
          ChatCardSummary(
            title: String(localized: "Connect account"), icon: connectorMark,
            subtitle: nil, status: status, showsDisclosure: false)
        }
      } else {
        reviewButton
      }
    }
    .task(id: loadsState) { if loadsState { await refresh() } }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active, loadsState, !busy,
        view?.status == "pending"
      {
        Task { await refresh(onReturn: true) }
      }
    }
  }

  private var reviewButton: some View {
    Group {
      if let view, view.allowsInlineApproval, errorMessage == nil {
        ChatActionCard {
          ChatCardHeader(title: view.dialog.title, icon: "shield-check") {
            Text(view.dialog.description).lineLimit(2)
          }
        } actions: {
          HStack(spacing: OkouSpace.sm) {
            Button("Details") { presented = true }
              .buttonStyle(ChatCardButtonStyle(emphasis: .detail))
            allowButton(view)
          }
          .disabled(busy)
        }
      } else {
        Button {
          presented = true
        } label: {
          ChatCardSummary(
            title: view?.dialog.title ?? String(localized: "Approval request"),
            icon: "shield-check", subtitle: nil, status: status)
        }
        .buttonStyle(.plain)
      }
    }
    .sheet(isPresented: $presented) {
      OkouApprovalSheet(title: String(localized: "Approval request")) {
        if let view {
          Section {
            ChatCardHeader(title: view.dialog.title, icon: "shield-check") {
              Text(view.dialog.description)
            }
            ForEach(Array(view.dialog.details.enumerated()), id: \.offset) { _, value in
              Text(value)
            }
          }
          ForEach(Array((view.dialog.groups ?? []).enumerated()), id: \.offset) { _, group in
            ApprovalDetailGroup(group: group)
          }
        }
        if view?.status != "pending" || errorMessage != nil { Text(status) }
      } footer: {
        if let view, view.status == "pending" {
          if view.approval != nil {
            HStack(spacing: OkouSpace.sm) {
              if view.dialog.actions.contains(where: { $0.id == "deny" }) {
                Button("Deny", role: .destructive) { decide(view, allow: false, duration: nil) }
                  .buttonStyle(ChatCardButtonStyle())
              }
              allowButton(view)
            }
            .disabled(busy)
          } else {
            Link("Review", destination: url)
          }
        }
      }
      .interactiveDismissDisabled(busy)
    }
  }

  private func allowButton(_ view: ChatActionView) -> some View {
    let durations = view.approval?.durations ?? []
    let duration = selected.flatMap { durations.contains($0) ? $0 : nil } ?? durations.first
    return HStack(spacing: OkouSpace.two) {
      Button {
        decide(view, allow: true, duration: duration)
      } label: {
        if busy {
          ProgressView()
        } else {
          Text(allowLabel(duration))
        }
      }
      .buttonStyle(ChatCardButtonStyle(emphasis: .primary))
      if durations.count > 1 {
        Menu {
          Picker("Duration", selection: Binding(get: { duration }, set: { selected = $0 })) {
            ForEach(durations, id: \.self) { Text(allowLabel($0)).tag(Optional($0)) }
          }
        } label: {
          OkouIcon("chevron-down", size: OkouIconSize.inline)
            .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
        }
        .accessibilityLabel("Duration")
      }
    }
  }

  private func allowLabel(_ duration: String?) -> String {
    switch duration {
    case "1h": String(localized: "Allow for 1 hour")
    case "24h": String(localized: "Allow for 24 hours")
    case "7d": String(localized: "Allow for \(7) days")
    case "14d": String(localized: "Allow for \(14) days")
    case "30d": String(localized: "Allow for \(30) days")
    case "always": String(localized: "Allow always")
    case .some(let value): String(localized: "Allow") + " " + value
    case nil: String(localized: "Allow")
    }
  }

  private func refresh(onReturn: Bool = false) async {
    do {
      let current = try await api.read()
      try Task.checkCancellation()
      if onReturn && (busy || view?.status != "pending") { return }
      errorMessage = nil
      view = current
      selected = nil
      icon = nil
      if current.isConnectorAuthorization, current.status == "pending" {
        let mark = try? await api.confirmationIcon(for: current)
        if !Task.isCancelled, view?.status == "pending" { icon = mark }
      }
    } catch {
      guard !Task.isCancelled else { return }
      if onReturn && (busy || view?.status != "pending") { return }
      view = nil
      errorMessage = String(localized: "Unable to load this request.")
    }
  }

  private func decide(_ request: ChatActionView, allow: Bool, duration: String?) {
    guard !busy else { return }
    busy = true
    errorMessage = nil
    Task {
      defer { busy = false }
      do {
        view = try await api.decide(request, allow: allow, duration: duration)
        presented = false
      } catch {
        await refresh()
        if view?.status == "pending" {
          errorMessage =
            (error as? APIClientError)?.statusCode == 409
            ? String(localized: "Options changed. Review before approving.")
            : String(localized: "Could not submit. Try again.")
        }
      }
    }
  }
}

private struct ApprovalDetailGroup: View {
  let group: ChatActionView.Dialog.DetailGroup
  @State private var expanded: Bool
  @State private var showAll = false

  init(group: ChatActionView.Dialog.DetailGroup) {
    self.group = group
    _expanded = State(initialValue: group.previewCount > 0)
  }

  var body: some View {
    let count = group.previewCount > 0 ? group.previewCount : group.items.count
    Section {
      DisclosureGroup(isExpanded: $expanded) {
        let visible = group.items.prefix(showAll ? group.items.count : count)
        ForEach(Array(visible.enumerated()), id: \.offset) { _, item in
          row(item.icon, item.label, item.description)
        }
        if count < group.items.count {
          Button {
            showAll.toggle()
          } label: {
            if showAll { Text("Show less") } else { Text("Load more") }
          }
          .buttonStyle(.borderless)
        }
      } label: {
        row(group.icon, group.title, group.description)
      }
    }
  }

  private func row(_ icon: String?, _ title: String, _ description: String?) -> some View {
    HStack(alignment: .top, spacing: OkouSpace.sm) {
      if let icon, let name = Self.icons[icon] {
        OkouIcon(name, size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.mutedForeground)
      }
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        Text(title).font(.okou(.callout).weight(.medium))
        if let description {
          Text(description).font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
        }
      }
      .fixedSize(horizontal: false, vertical: true)
    }
  }

  private static let icons = [
    "terminal": "terminal", "monitor": "monitor", "server": "terminal", "network": "globe",
    "connector": "link", "phone": "smartphone", "file": "file"
  ]
}

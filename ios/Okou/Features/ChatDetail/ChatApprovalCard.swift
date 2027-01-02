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
  @State private var catalogs: [String: ChatPermissionMetadata] = [:]
  @State private var selected: String?
  @State private var presented = false
  @State private var busy = false
  @State private var expired = false
  @State private var errorMessage: String?

  private struct Decision {
    let label: String
    let icon: String
    let tone: OkouApprovalStatusRow.Tone
  }

  private var decision: Decision? {
    guard let view else { return nil }
    switch view.status {
    case "pending": return nil
    case "approved":
      return Decision(
        label: String(localized: "Approved", table: "Approval"), icon: "circle-check",
        tone: .success)
    case "denied":
      return Decision(label: String(localized: "Denied"), icon: "circle-x", tone: .muted)
    case "expired":
      return Decision(label: String(localized: "Expired"), icon: "hourglass", tone: .muted)
    case "completed":
      let label =
        view.isConnectorAuthorization
        ? String(localized: "Connected") : String(localized: "Completed", table: "Approval")
      return Decision(label: label, icon: "circle-check", tone: .success)
    default:
      return Decision(
        label: String(localized: "Cancelled", table: "Approval"), icon: "circle-x", tone: .muted)
    }
  }

  private var status: String {
    if let errorMessage { return errorMessage }
    guard let view else { return String(localized: "Loading request…") }
    guard let decision else { return view.dialog.description }
    guard view.continued else { return decision.label }
    return decision.label + " · " + String(localized: "Task queued", table: "Approval")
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
            batchID: id,
            approvals: approvals, loadsState: loadsState)
        }
      } else if let view, view.isConnectorAuthorization, view.status == "pending" {
        Link(destination: url) {
          ChatCardSummary(
            title: String(localized: "Connect account"), icon: connectorMark,
            subtitle: view.dialog.details.first, status: String(localized: "Connect"))
        }
        .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
      } else if expired {
        ChatCardSummary(
          title: String(localized: "Approval request", table: "Approval"),
          icon: "hourglass", subtitle: nil, status: String(localized: "Expired"))
      } else {
        reviewButton
      }
    }
    .task(id: loadsState) { if loadsState { await refresh() } }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active, loadsState, !busy, !expired,
        view == nil || view?.status == "pending"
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
            title: view?.dialog.title ?? String(localized: "Approval request", table: "Approval"),
            icon: decision?.icon ?? "shield-check", subtitle: nil, status: status)
        }
        .buttonStyle(.plain)
      }
    }
    .sheet(isPresented: $presented) {
      OkouApprovalSheet(title: String(localized: "Approval request", table: "Approval")) {
        if let errorMessage {
          OkouApprovalStatusRow(message: errorMessage, icon: "circle-alert", tone: .destructive)
        } else if view == nil {
          Text(status)
        }
        if let view {
          Section {
            ApprovalHeader(view: view, catalogs: catalogs)
            if let decision {
              OkouApprovalStatusRow(
                message: decision.label, icon: decision.icon, tone: decision.tone)
              if view.continued {
                OkouApprovalStatusRow(
                  message: String(localized: "Task queued", table: "Approval"), icon: "clock")
              }
            }
            ForEach(Array(view.dialog.details.enumerated()), id: \.offset) { _, value in
              Text(value)
            }
          }
          ForEach(Array((view.dialog.groups ?? []).enumerated()), id: \.offset) { _, group in
            ApprovalDetailGroup(
              group: group, catalog: group.icon == "connector" ? catalogs[group.title] : nil)
          }
        }
      } footer: {
        if view == nil, errorMessage != nil {
          Button(String(localized: "Check status")) {
            errorMessage = nil
            Task { await refresh() }
          }
        } else if let view, view.status == "pending" {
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
            Link(String(localized: "Review", table: "Approval"), destination: url)
          }
        }
      }
      .interactiveDismissDisabled(busy)
      .task(id: view?.permissions.map(\.slug)) {
        guard let view else { return }
        for slug in Set(view.permissions.map(\.slug)) {
          let catalog = try? await api.permissionMetadata(for: view, slug: slug)
          guard !Task.isCancelled else { return }
          catalogs[slug] = catalog
        }
      }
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
          Text(
            view.isSubscriptionReset
              ? String(localized: "Use 1 reset credit", table: "Approval") : allowLabel(duration))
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
      if onReturn && (busy || (view != nil && view?.status != "pending")) { return }
      expired = false
      errorMessage = nil
      view = current
      if let selected, current.approval?.durations?.contains(selected) != true {
        self.selected = nil
      }
      icon = nil
      if current.isConnectorAuthorization, current.status == "pending" {
        let mark = try? await api.confirmationIcon(for: current)
        if !Task.isCancelled, view?.status == "pending" { icon = mark }
      }
    } catch {
      guard !Task.isCancelled else { return }
      if onReturn && (busy || (view != nil && view?.status != "pending")) { return }
      view = nil
      if (error as? APIClientError)?.statusCode == 404 {
        expired = true
        errorMessage = nil
      } else {
        expired = false
        errorMessage = String(localized: "Unable to load this request.", table: "Approval")
      }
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
            ? String(localized: "Options changed. Review before approving.", table: "Approval")
            : String(
              localized: "Decision unconfirmed. Check the request status.", table: "Approval")
        }
      }
    }
  }
}

private struct ApprovalHeader: View {
  let view: ChatActionView
  let catalogs: [String: ChatPermissionMetadata]

  var body: some View {
    let permissions = view.permissions
    if permissions.count == 1, let item = permissions.first,
      view.dialog.groups?.contains(where: { $0.icon == "connector" }) != true,
      let service = catalogs[item.slug],
      let text = service.permissions.first(where: { $0.name == item.name })?.description
    {
      ChatCardHeader(title: service.label, icon: "shield-check") {
        Text(text).foregroundStyle(OkouColor.foreground)
        Text(view.dialog.title).font(.okou(.caption))
        Text(view.dialog.description)
      }
    } else {
      ChatCardHeader(title: view.dialog.title, icon: "shield-check") {
        Text(view.dialog.description)
      }
    }
  }
}

private struct ApprovalDetailGroup: View {
  let group: ChatActionView.Dialog.DetailGroup
  let catalog: ChatPermissionMetadata?
  @State private var expanded: Bool
  @State private var showAll = false

  init(group: ChatActionView.Dialog.DetailGroup, catalog: ChatPermissionMetadata?) {
    self.catalog = catalog
    self.group = group
    _expanded = State(initialValue: group.previewCount > 0)
  }

  var body: some View {
    let count = group.previewCount > 0 ? group.previewCount : group.items.count
    Section {
      DisclosureGroup(isExpanded: $expanded) {
        let visible = group.items.prefix(showAll ? group.items.count : count)
        ForEach(Array(visible.enumerated()), id: \.offset) { _, item in
          if item.description == nil,
            let text = catalog?.permissions.first(where: { $0.name == item.label })?.description
          {
            row(item.icon, text, item.label)
          } else {
            row(item.icon, item.label, item.description)
          }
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
        row(group.icon, catalog?.label ?? group.title, group.description)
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

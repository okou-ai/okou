import CCStateSwiftUI
import ChatData
import SwiftUI

struct ChatApprovalCard: View {
  let id: UUID
  let url: URL
  let loadsState: Bool
  let approvals: ApprovalCardRegistry
  @State private var store: ChatApprovalStore?

  var body: some View {
    if let store {
      StoreProvider(approvals.stateStore) {
        ChatApprovalContent(store: store, url: url, loadsState: loadsState, approvals: approvals)
      }
    } else {
      ChatApprovalStore.Presentation().summary
        .task(id: loadsState) {
          guard loadsState, !Task.isCancelled else { return }
          store = approvals.chatAction(id: id)
        }
    }
  }
}

extension ChatApprovalStore.Presentation {
  var view: ChatActionView? { review?.view }

  @MainActor var summary: ChatCardSummary<OkouIcon> {
    ChatCardSummary(
      title: view?.dialog.title ?? String(localized: "Approval request", table: "Approval"),
      icon: decision?.icon ?? "shield-check", subtitle: nil, status: status)
  }

  struct Decision {
    let label: String
    let icon: String
    let tone: OkouApprovalStatusRow.Tone
  }

  var decision: Decision? {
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

  var status: String {
    if let errorMessage { return errorMessage }
    guard let view else { return String(localized: "Loading request…") }
    guard let decision else { return view.dialog.description }
    guard view.continued else { return decision.label }
    return decision.label + " · " + String(localized: "Task queued", table: "Approval")
  }

  var allowTitle: String {
    view?.isSubscriptionReset == true
      ? String(localized: "Use 1 reset credit", table: "Approval")
      : Self.allowLabel(review?.duration)
  }

  static func allowLabel(_ duration: String?) -> String {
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
}

private struct ChatApprovalContent: View {
  let store: ChatApprovalStore
  let url: URL
  let loadsState: Bool
  let approvals: ApprovalCardRegistry
  @Environment(\.scenePhase) private var scenePhase
  @LoadableValue private var presentation: Loadable<ChatApprovalStore.Presentation>
  @State private var icon: ChatConnectorConfirmationIcon?
  @ScaledMetric(relativeTo: .body) private var side = OkouIconSize.inline
  @State private var catalogs: [String: ChatPermissionMetadata] = [:]
  @State private var presented = false

  init(store: ChatApprovalStore, url: URL, loadsState: Bool, approvals: ApprovalCardRegistry) {
    self.store = store
    self.url = url
    self.loadsState = loadsState
    self.approvals = approvals
    _presentation = LoadableValue(store.presentation)
  }

  private var state: ChatApprovalStore.Presentation {
    loadsState ? presentation.data ?? .init() : .init()
  }

  private var view: ChatActionView? { state.view }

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
      } else {
        reviewButton
      }
    }
    .task(id: state.activation) {
      if state.activation != nil { await store.load() }
    }
    .task(
      id: view?.isConnectorAuthorization == true ? state.review.map(ObjectIdentifier.init) : nil
    ) {
      icon = nil
      guard let view, view.isConnectorAuthorization, view.status == "pending" else { return }
      let mark = try? await store.api.confirmationIcon(for: view)
      guard !Task.isCancelled else { return }
      icon = mark
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active, loadsState, state.submitting == nil { Task { await store.load() } }
    }
  }

  private var reviewButton: some View {
    Group {
      if let review = state.review, review.view.allowsInlineApproval, state.errorMessage == nil {
        ChatActionCard {
          ChatCardHeader(title: review.view.dialog.title, icon: "shield-check") {
            Text(review.view.dialog.description).lineLimit(2)
          }
        } actions: {
          HStack(spacing: OkouSpace.sm) {
            Button("Details") { presented = true }
              .buttonStyle(ChatCardButtonStyle(emphasis: .detail))
              .disabled(!state.canDecide)
            allowButton(review)
          }
        }
      } else {
        Button {
          presented = true
        } label: {
          state.summary
        }
        .buttonStyle(.plain)
      }
    }
    .sheet(isPresented: $presented) {
      OkouApprovalSheet(title: String(localized: "Approval request", table: "Approval")) {
        if let errorMessage = state.errorMessage {
          OkouApprovalStatusRow(message: errorMessage, icon: "circle-alert", tone: .destructive)
        } else if view == nil {
          Text(state.status)
        }
        if let view {
          Section {
            ApprovalHeader(view: view, catalogs: catalogs)
            if let decision = state.decision {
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
        if view == nil, state.errorMessage != nil {
          Button(String(localized: "Check status")) {
            Task { await store.load() }
          }
        } else if let review = state.review, review.view.status == "pending" {
          if review.view.approval != nil {
            HStack(spacing: OkouSpace.sm) {
              if review.view.dialog.actions.contains(where: { $0.id == "deny" }) {
                decisionButton(review, allow: false, label: String(localized: "Deny"))
              }
              allowButton(review)
            }
          } else {
            Link(String(localized: "Review", table: "Approval"), destination: url)
          }
        }
      }
      .interactiveDismissDisabled(state.submitting != nil)
      .task(id: view?.permissions.map(\.slug)) {
        guard let view else { return }
        for slug in Set(view.permissions.map(\.slug)) {
          let catalog = try? await store.api.permissionMetadata(for: view, slug: slug)
          guard !Task.isCancelled else { return }
          catalogs[slug] = catalog
        }
      }
    }
  }

  private func allowButton(_ review: ChatApprovalStore.Review) -> some View {
    let durations = review.view.approval?.durations ?? []
    return HStack(spacing: OkouSpace.two) {
      decisionButton(review, allow: true, label: state.allowTitle)
      if durations.count > 1 {
        Menu {
          Picker(
            "Duration",
            selection: Binding(
              get: { review.duration },
              set: { if let duration = $0 { store.select(duration, for: review) } })
          ) {
            ForEach(durations, id: \.self) {
              Text(ChatApprovalStore.Presentation.allowLabel($0)).tag(Optional($0))
            }
          }
        } label: {
          OkouIcon("chevron-down", size: OkouIconSize.inline)
            .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
        }
        .accessibilityLabel("Duration")
        .disabled(!state.canDecide)
      }
    }
  }

  private func decisionButton(_ review: ChatApprovalStore.Review, allow: Bool, label: String)
    -> some View
  {
    ApprovalDecisionButton(label: label, allow: allow, state: state) { control in
      guard let task = store.decide(review, allow: allow, control: control) else { return }
      Task { if await task.value { presented = false } }
    }
  }
}

private struct ApprovalDecisionButton: View {
  let label: String
  let allow: Bool
  let state: ChatApprovalStore.Presentation
  let action: (UUID) -> Void
  @State private var control = UUID()

  var body: some View {
    let button = state.buttonState(for: control)
    Button(role: allow ? nil : .destructive) {
      action(control)
    } label: {
      Text(label)
        .opacity(button == .submitting ? 0 : 1)
        .overlay { if button == .submitting { ProgressView() } }
    }
    .accessibilityLabel(label)
    .disabled(button != .enabled)
    .buttonStyle(ChatCardButtonStyle(emphasis: allow ? .primary : .standard))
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

import CCStateSwiftUI
import ChatData
import SwiftUI

/// The flag changes presentation only. Disabled/unconfirmed clients retain the portable web URL.
struct MailDraftBatchEntry: View {
  let action: ChatMailDraftBatchAction
  let approvals: ApprovalCardRegistry
  let loadsState: Bool

  var body: some View {
    StoreProvider(approvals.stateStore) {
      MailDraftBatchGate(action: action, approvals: approvals, loadsState: loadsState)
    }
  }
}

private struct MailDraftBatchGate: View {
  let action: ChatMailDraftBatchAction
  let approvals: ApprovalCardRegistry
  let loadsState: Bool
  @LoadableValue private var enabled: Loadable<Bool>

  init(action: ChatMailDraftBatchAction, approvals: ApprovalCardRegistry, loadsState: Bool) {
    self.action = action
    self.approvals = approvals
    self.loadsState = loadsState
    _enabled = LoadableValue(approvals.mailBatchEnabled)
  }

  var body: some View {
    if enabled.data == true {
      MailDraftBatchCard(store: approvals.mailDraftBatch(action), loadsState: loadsState)
        .id(action.identity)
    } else {
      Link(action.title, destination: action.url)
    }
  }
}

private struct MailDraftBatchCard: View {
  private enum Filter: Hashable { case all, draft, sent }
  private enum Confirmation {
    case send([String])
    case discard(String)
  }

  let store: MailDraftBatchStore
  let loadsState: Bool
  @LoadableValue private var values: Loadable<[MailDraftBatchStore.Item]>
  @LoadableValue private var working: Loadable<Bool>
  @LoadableValue private var activation: Loadable<[Int]>
  @State private var showsDetails = false
  @State private var filter = Filter.all
  @State private var selected = Set<String>()
  @State private var expanded = Set<String>()
  @State private var confirmation: Confirmation?

  init(store: MailDraftBatchStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _values = LoadableValue(store.items)
    _working = LoadableValue(store.workingValue)
    _activation = LoadableValue(store.activationValue)
  }

  private var items: [MailDraftBatchStore.Item] { values.data ?? [] }
  private var isWorking: Bool { working.data ?? false }
  private var readyIDs: [String] { items.filter(\.isReady).map(\.id) }
  private var selectedIDs: [String] { readyIDs.filter { selected.contains($0) } }
  private var summaryStatus: String {
    let sent = items.filter { $0.draft?.status == .sent }.count
    return String(localized: "\(sent) sent · \(readyIDs.count) ready")
  }
  private var visible: [MailDraftBatchStore.Item] {
    items.filter { item in
      switch filter {
      case .all: true
      case .draft: item.draft?.status == .draft
      case .sent: item.draft?.status == .sent
      }
    }
  }
  private var visibleReadyIDs: Set<String> { Set(visible.filter(\.isReady).map(\.id)) }
  private var visibleIDs: Set<String> { Set(visible.map(\.id)) }

  var body: some View {
    Button { showsDetails = true } label: {
      ChatCardSummary(
        title: store.action.title, icon: "mail",
        subtitle: String(localized: "\(store.cards.count) emails"), status: summaryStatus)
    }
    .buttonStyle(.plain)
    .accessibilityIdentifier("mail-draft-batch")
    .task(id: loadsState ? activation.data ?? [] : []) {
      if loadsState { await store.load() }
    }
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(title: store.action.title, detents: [.large]) {
        controls
        ForEach(visible) { item in
          if let card = store.cards.first(where: { $0.id == item.id }) {
            MailDraftBatchRow(
              card: card, item: item,
              selected: selection(item), expanded: expansion(item.id),
              commandsDisabled: isWorking || confirmation != nil,
              send: { confirmation = .send([item.id]) },
              discard: { confirmation = .discard(item.id) })
          }
        }
      } footer: {
        HStack(spacing: OkouSpace.sm) {
          Button("Send selected (\(selectedIDs.count))") { confirmation = .send(selectedIDs) }
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
            .disabled(isWorking || selectedIDs.isEmpty || confirmation != nil)
          Button {
            confirmation = .send(readyIDs)
          } label: {
            ChatSettingsActionLabel(title: "Send all ready", isBusy: isWorking)
          }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
          .disabled(isWorking || readyIDs.isEmpty || confirmation != nil)
        }
      }
      .task { await store.refresh() }
      .onDisappear { store.cancelSending() }
      .confirmationDialog(
        confirmationTitle,
        isPresented: Binding(
          get: { confirmation != nil }, set: { if !$0 { confirmation = nil } }),
        titleVisibility: .visible, presenting: confirmation
      ) { pending in
        switch pending {
        case .send(let ids):
          Button("Send") {
            confirmation = nil
            Task { await store.send(ids: ids) }
          }
        case .discard(let id):
          Button("Discard", role: .destructive) {
            confirmation = nil
            if let card = store.cards.first(where: { $0.id == id }) {
              Task { await card.discard() }
            }
          }
        }
        Button("Cancel", role: .cancel) { confirmation = nil }
      }
    }
  }

  private var confirmationTitle: String {
    switch confirmation {
    case .send(let ids): String(localized: "Send \(ids.count) emails?")
    case .discard: String(localized: "Discard this draft?")
    case nil: ""
    }
  }

  private var controls: some View {
    Section {
      OkouSegmentControl(
        selection: $filter, options: [(.all, "All"), (.draft, "Draft"), (.sent, "Sent")])
      Toggle(
        "Select all ready",
        isOn: Binding(
          get: { !visibleReadyIDs.isEmpty && visibleReadyIDs.isSubset(of: selected) },
          set: { value in
            if value { selected.formUnion(visibleReadyIDs) }
            else { selected.subtract(visibleReadyIDs) }
          }))
        .disabled(isWorking || visibleReadyIDs.isEmpty || confirmation != nil)
      Button(
        expanded.isSuperset(of: visibleIDs)
          ? String(localized: "Collapse all") : String(localized: "Expand all")
      ) {
        if expanded.isSuperset(of: visibleIDs) { expanded.subtract(visibleIDs) }
        else { expanded.formUnion(visibleIDs) }
      }
      .disabled(visibleIDs.isEmpty)
    }
  }

  private func selection(_ item: MailDraftBatchStore.Item) -> Binding<Bool> {
    Binding(
      get: { item.isReady && selected.contains(item.id) },
      set: { value in
        if value, item.isReady { selected.insert(item.id) }
        else { selected.remove(item.id) }
      })
  }

  private func expansion(_ id: String) -> Binding<Bool> {
    Binding(
      get: { expanded.contains(id) },
      set: { value in
        if value { expanded.insert(id) } else { expanded.remove(id) }
      })
  }
}

private struct MailDraftBatchRow: View {
  let card: MailDraftCardStore
  let item: MailDraftBatchStore.Item
  @Binding var selected: Bool
  @Binding var expanded: Bool
  let commandsDisabled: Bool
  let send: () -> Void
  let discard: () -> Void
  @LoadableValue private var phase: Loadable<ChatMailDraft?>

  init(
    card: MailDraftCardStore, item: MailDraftBatchStore.Item,
    selected: Binding<Bool>, expanded: Binding<Bool>, commandsDisabled: Bool,
    send: @escaping () -> Void, discard: @escaping () -> Void
  ) {
    self.card = card
    self.item = item
    _selected = selected
    _expanded = expanded
    self.commandsDisabled = commandsDisabled
    self.send = send
    self.discard = discard
    _phase = LoadableValue(task: card.value, keepLast: true)
  }

  var body: some View {
    Section {
      Toggle(isOn: $selected) {
        VStack(alignment: .leading, spacing: OkouSpace.xs) {
          Text(verbatim: subject)
            .font(.okou(.body).weight(.medium))
          if let draft = item.draft {
            Text(verbatim: String(localized: "\(provider(draft)) · From: \(draft.from)"))
              .font(.okou(.subheadline))
              .foregroundStyle(OkouColor.mutedForeground)
            Text(verbatim: status(draft))
              .font(.okou(.footnote))
              .foregroundStyle(OkouColor.mutedForeground)
          }
        }
      }
      .disabled(commandsDisabled || !item.isReady)
      DisclosureGroup("Email details", isExpanded: $expanded) {
        details
      }
      .accessibilityLabel(String(localized: "Email details: \(subject)"))
      if let error = item.attempt.error {
        OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
      }
      if case .hasError(let error) = phase {
        OkouLoadErrorRow(message: ChatRequestFailure.message(for: error)) { await card.refresh() }
      } else if phase.state == .loading, item.draft == nil {
        OkouLoadingRow("Loading email draft…")
      } else if case .hasData(nil) = phase {
        OkouApprovalStatusRow(
          message: String(localized: "Email draft unavailable. It was sent or deleted elsewhere."),
          icon: "mail")
      }
      if item.attempt.requiresReadback {
        Button("Check draft status") { Task { await card.refresh() } }
          .disabled(item.attempt.isWorking)
      }
    }
  }

  @ViewBuilder private var details: some View {
    if let draft = item.draft {
      OkouApprovalDetailRow(title: "Provider", value: provider(draft))
      OkouApprovalDetailRow(
        title: "From", value: draft.fromName.map { "\($0) <\(draft.from)>" } ?? draft.from)
      OkouApprovalDetailRow(title: "To", value: draft.to.joined(separator: ", "))
      if !draft.cc.isEmpty {
        OkouApprovalDetailRow(title: "Cc", value: draft.cc.joined(separator: ", "))
      }
      if !draft.bcc.isEmpty {
        OkouApprovalDetailRow(title: "Bcc", value: draft.bcc.joined(separator: ", "))
      }
      OkouApprovalDetailRow(title: "Subject", value: subject)
      OkouApprovalDetailRow(title: "Status", value: status(draft))
      if draft.detailAvailable {
        Text(verbatim: draft.body)
          .font(.okou(.body))
          .textSelection(.enabled)
        if !draft.attachments.isEmpty {
          OkouApprovalDetailRow(
            title: "Attachments", value: draft.attachments.map(\.filename).joined(separator: ", "))
        }
      }
      if draft.needsReconnect {
        OkouApprovalStatusRow(
          message: String(localized: "Reconnect your mail account on the web to send this draft."),
          icon: "mail")
      }
      if let link = providerLink(draft) {
        OkouApprovalLinkRow(
          title: draft.provider == "outlook" ? "Open in Outlook" : "Open in Gmail", destination: link)
      }
      if draft.status == .draft, draft.detailAvailable {
        HStack(spacing: OkouSpace.sm) {
          Button("Discard", role: .destructive, action: discard)
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
            .disabled(commandsDisabled || item.attempt.isWorking || item.attempt.requiresReadback)
          Button("Send", action: send)
            .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true))
            .disabled(commandsDisabled || !item.isReady)
        }
      }
    }
  }

  private var subject: String {
    guard let draft = item.draft else { return String(localized: "Email") }
    return draft.subject.isEmpty ? String(localized: "(No subject)") : draft.subject
  }

  private func provider(_ draft: ChatMailDraft) -> String {
    draft.provider == "outlook" ? "Outlook" : "Gmail"
  }

  private func providerLink(_ draft: ChatMailDraft) -> URL? {
    if draft.provider == "outlook" { return draft.outlookWebLink }
    return URL(string: "https://mail.google.com/mail/u/0/#drafts")
  }

  private func status(_ draft: ChatMailDraft) -> String {
    if item.attempt.requiresReadback { return String(localized: "Check draft status") }
    return switch draft.status {
    case .draft: String(localized: "Draft · not sent")
    case .sending: String(localized: "Sending…")
    case .sent: String(localized: "Sent")
    case .deleted: String(localized: "Discarded")
    }
  }
}

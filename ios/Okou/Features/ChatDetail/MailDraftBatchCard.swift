import CCStateSwiftUI
import ChatData
import SwiftUI

/// Disabled/unconfirmed clients retain the portable web URL without constructing batch resources.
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

/// The review link itself, for a client that does not open the batch natively.
struct MailDraftBatchWebLink: View {
  let action: ChatMailDraftBatchAction

  var body: some View {
    Link(String(localized: "Batch email"), destination: action.url)
  }
}

private struct MailDraftBatchGate: View {
  let action: ChatMailDraftBatchAction
  let approvals: ApprovalCardRegistry
  let loadsState: Bool
  @LoadableValue private var enabled: Loadable<Bool>
  @State private var link: MailDraftBatchLinkStore?

  init(action: ChatMailDraftBatchAction, approvals: ApprovalCardRegistry, loadsState: Bool) {
    self.action = action
    self.approvals = approvals
    self.loadsState = loadsState
    _enabled = LoadableValue(approvals.mailBatchEnabled)
  }

  var body: some View {
    // Keep the resolving task mounted while the enabled card has no link store to display.
    VStack(alignment: .leading, spacing: 0) {
      if enabled.data == true {
        if let link {
          MailDraftBatchLinkPhase(link: link, approvals: approvals, loadsState: loadsState)
            .id(action.batchID)
        }
      } else {
        MailDraftBatchWebLink(action: action)
      }
    }
    .task(id: enabled.data == true ? action.batchID : nil) {
      link = enabled.data == true ? approvals.mailDraftBatchLink(action) : nil
    }
  }
}

/// A streaming or inactive transcript shows the card without reading the batch.
private struct MailDraftBatchLinkPhase: View {
  let link: MailDraftBatchLinkStore
  let approvals: ApprovalCardRegistry
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<MailDraftBatchLinkStore.Presentation>

  init(link: MailDraftBatchLinkStore, approvals: ApprovalCardRegistry, loadsState: Bool) {
    self.link = link
    self.approvals = approvals
    self.loadsState = loadsState
    _presentation = LoadableValue(link.presentation)
  }

  var body: some View {
    if loadsState, presentation.data?.isActive == true {
      MailDraftBatchLinkValue(link: link, approvals: approvals)
    } else {
      MailDraftBatchPendingCard(status: String(localized: "Loading emails…"))
    }
  }
}

private struct MailDraftBatchLinkValue: View {
  let link: MailDraftBatchLinkStore
  let approvals: ApprovalCardRegistry
  @LoadableValue private var batch: Loadable<ChatMailDraftBatch?>
  @State private var store: MailDraftBatchStore?

  init(link: MailDraftBatchLinkStore, approvals: ApprovalCardRegistry) {
    self.link = link
    self.approvals = approvals
    _batch = LoadableValue(task: link.batch, keepLast: true)
  }

  private var loaded: ChatMailDraftBatch? { batch.data ?? nil }

  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      // The first confirmed read builds the review. Later reads only change its status, so a
      // failed or missing re-read never dismisses an open review or stops its sends.
      if let store {
        MailDraftBatchCard(store: store, link: link, batch: batch)
      } else {
        switch batch {
        case .hasData(.some), .loading:
          MailDraftBatchPendingCard(status: String(localized: "Loading emails…"))
        case .hasData(nil):
          MailDraftBatchPendingCard(status: String(localized: "Email batch unavailable"))
        case .hasError:
          Button {
            link.refresh()
          } label: {
            ChatCardSummary(
              title: String(localized: "Batch email"), icon: "mail", subtitle: nil,
              status: String(localized: "Tap to try again"))
          }
          .buttonStyle(.plain)
        }
      }
    }
    .task(id: loaded != nil) {
      if let loaded { store = approvals.mailDraftBatch(link.action, batch: loaded) }
    }
    .onDisappear { store?.cancelSending() }
  }
}

private struct MailDraftBatchPendingCard: View {
  let status: String

  var body: some View {
    ChatCardSummary(
      title: String(localized: "Batch email"), icon: "mail", subtitle: nil, status: status,
      showsDisclosure: false)
  }
}

private enum MailDraftBatchConfirmation {
  case send([String])
  case discard(String)
}

private struct MailDraftBatchCard: View {
  private enum Filter: Hashable { case all, draft, sent }
  private static let pageSize = 20

  let store: MailDraftBatchStore
  let link: MailDraftBatchLinkStore
  /// The latest batch read; its members' statuses are Okou's record as of that read.
  let batch: Loadable<ChatMailDraftBatch?>
  @LoadableValue private var values: Loadable<[MailDraftBatchStore.Item]>
  @LoadableValue private var working: Loadable<Bool>
  @LoadableValue private var activation: Loadable<[Int]>
  @State private var showsDetails = false
  @State private var reviewReady = false
  @State private var filter = Filter.all
  @State private var visibleLimit = pageSize
  @State private var selected = Set<String>()
  @State private var selectionInitialized = false
  @State private var expanded = Set<String>()
  @State private var confirmation: MailDraftBatchConfirmation?

  init(
    store: MailDraftBatchStore, link: MailDraftBatchLinkStore,
    batch: Loadable<ChatMailDraftBatch?>
  ) {
    self.store = store
    self.link = link
    self.batch = batch
    _values = LoadableValue(store.items)
    _working = LoadableValue(store.workingValue)
    _activation = LoadableValue(store.activationValue)
  }

  private var items: [MailDraftBatchStore.Item] { values.data ?? [] }
  private var isWorking: Bool { working.data ?? false }
  private var readyIDs: [String] { items.filter(\.isReady).map(\.id) }
  private var selectedIDs: [String] { readyIDs.filter { selected.contains($0) } }
  private var summaryStatus: String {
    switch batch {
    case .hasData(let value?):
      let record = Dictionary(
        value.drafts.map { ($0.mailDraftId, $0.status) }, uniquingKeysWith: { first, _ in first })
      // A member read or written during this visit is newer than the batch's record.
      let statuses = items.map { item in item.draft?.status ?? record[item.id].flatMap { $0 } }
      let sent = statuses.filter { $0 == .sent }.count
      let unsent = statuses.filter { $0 == .draft }.count
      return String(localized: "\(sent) sent · \(unsent) not sent")
    case .hasData(nil):
      return String(localized: "Email batch unavailable")
    case .loading:
      return String(localized: "Loading emails…")
    case .hasError:
      return String(localized: "View details to try again")
    }
  }
  private var filtered: [MailDraftBatchStore.Item] {
    items.filter { item in
      switch filter {
      case .all: true
      case .draft: item.draft?.status == .draft
      case .sent: item.draft?.status == .sent
      }
    }
  }
  private var filteredReadyIDs: Set<String> { Set(filtered.filter(\.isReady).map(\.id)) }
  private var filteredIDs: Set<String> { Set(filtered.map(\.id)) }

  var body: some View {
    Button {
      reviewReady = false
      visibleLimit = Self.pageSize
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: store.title, icon: "mail",
        subtitle: String(localized: "\(store.cards.count) emails"), status: summaryStatus)
    }
    .buttonStyle(.plain)
    .accessibilityIdentifier("mail-draft-batch")
    .sheet(isPresented: $showsDetails) {
      let rows = filtered
      let visible = rows.prefix(visibleLimit)
      OkouApprovalSheet(title: store.title, detents: [.large]) {
        if case .hasError(let error) = batch {
          OkouLoadErrorRow(message: ChatRequestFailure.message(for: error)) { link.refresh() }
        }
        controls
        ForEach(visible) { item in
          if let card = store.cards.first(where: { $0.id == item.id }) {
            MailDraftBatchRow(
              store: store, card: card, item: item,
              selected: selection(item), expanded: expansion(item.id),
              confirmation: $confirmation,
              commandsDisabled: !reviewReady || isWorking || confirmation != nil
            )
            .onAppear {
              if item.id == visible.last?.id && visible.count < rows.count {
                visibleLimit = visible.count + Self.pageSize
              }
            }
          }
        }
      } footer: {
        Button {
          confirmation = .send(selectedIDs)
        } label: {
          ChatSettingsActionLabel(
            title: reviewReady ? sendTitle : "Send", isBusy: !reviewReady || isWorking)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
        .disabled(!reviewReady || isWorking || selectedIDs.isEmpty || confirmation != nil)
      }
      // Only an open review reads its emails, again whenever the conversation reactivates them.
      .task(id: activation.data ?? []) {
        await store.refresh()
        guard !Task.isCancelled else { return }
        initializeSelection()
        reviewReady = true
      }
      .onChange(of: filter) { visibleLimit = Self.pageSize }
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
            Task { await store.discard(id: id) }
          }
        }
        Button("Cancel", role: .cancel) { confirmation = nil }
      }
    }
  }

  private var sendTitle: LocalizedStringKey {
    selectedIDs.count == readyIDs.count
      ? "Send all (\(selectedIDs.count))"
      : "Send selected (\(selectedIDs.count))"
  }

  private func initializeSelection() {
    guard !selectionInitialized else { return }
    selected = Set(store.readyIDs)
    selectionInitialized = true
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
          get: { !filteredReadyIDs.isEmpty && filteredReadyIDs.isSubset(of: selected) },
          set: { value in
            if value {
              selected.formUnion(filteredReadyIDs)
            } else {
              selected.subtract(filteredReadyIDs)
            }
          })
      )
      .disabled(
        !reviewReady || isWorking || filteredReadyIDs.isEmpty || confirmation != nil)
      Button(
        expanded.isSuperset(of: filteredIDs)
          ? String(localized: "Collapse all") : String(localized: "Expand all")
      ) {
        if expanded.isSuperset(of: filteredIDs) {
          expanded.subtract(filteredIDs)
        } else {
          expanded.formUnion(filteredIDs)
        }
      }
      .disabled(filteredIDs.isEmpty)
    }
  }

  private func selection(_ item: MailDraftBatchStore.Item) -> Binding<Bool> {
    Binding(
      get: { item.isReady && selected.contains(item.id) },
      set: { value in
        if value, item.isReady { selected.insert(item.id) } else { selected.remove(item.id) }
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
  let store: MailDraftBatchStore
  let card: MailDraftCardStore
  let item: MailDraftBatchStore.Item
  @Binding var selected: Bool
  @Binding var expanded: Bool
  @Binding var confirmation: MailDraftBatchConfirmation?
  let commandsDisabled: Bool
  @LoadableValue private var phase: Loadable<ChatMailDraft?>

  init(
    store: MailDraftBatchStore, card: MailDraftCardStore, item: MailDraftBatchStore.Item,
    selected: Binding<Bool>, expanded: Binding<Bool>,
    confirmation: Binding<MailDraftBatchConfirmation?>, commandsDisabled: Bool
  ) {
    self.store = store
    self.card = card
    self.item = item
    _selected = selected
    _expanded = expanded
    _confirmation = confirmation
    self.commandsDisabled = commandsDisabled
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
        OkouLoadErrorRow(message: ChatRequestFailure.message(for: error)) {
          await store.refresh(id: item.id)
        }
      } else if phase.state == .loading, item.draft == nil {
        OkouLoadingRow("Loading email draft…")
      } else if case .hasData(nil) = phase {
        OkouApprovalStatusRow(
          message: String(localized: "Email draft unavailable. It was sent or deleted elsewhere."),
          icon: "mail")
      }
      if item.attempt.requiresReadback {
        Button("Check draft status") { Task { await store.refresh(id: item.id) } }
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
          title: draft.provider == "outlook" ? "Open in Outlook" : "Open in Gmail",
          destination: link)
      }
      if draft.status == .draft, draft.detailAvailable {
        HStack(spacing: OkouSpace.sm) {
          Button("Discard", role: .destructive) { confirmation = .discard(item.id) }
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
            .disabled(commandsDisabled || item.attempt.isWorking || item.attempt.requiresReadback)
          Button("Send") { confirmation = .send([item.id]) }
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

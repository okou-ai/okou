import CCState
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
  @LoadableValue private var bounceEnabled: Loadable<Bool>
  @State private var store: MailDraftBatchStore?

  init(link: MailDraftBatchLinkStore, approvals: ApprovalCardRegistry) {
    self.link = link
    self.approvals = approvals
    _batch = LoadableValue(task: link.batch, keepLast: true)
    _bounceEnabled = LoadableValue(approvals.mailBounceEnabled)
  }

  private var loaded: ChatMailDraftBatch? { batch.data ?? nil }

  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      // The first confirmed read builds the review. Later reads only change its status, so a
      // failed or missing re-read never dismisses an open review or stops its sends.
      if let store {
        MailDraftBatchCard(
          store: store, link: link, batch: batch, showsBounce: bounceEnabled.data == true,
          icon: approvals.mailBatchIcon(for: loaded))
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

private struct MailBatchHeader: View {
  let title: String
  let status: String
  let icon: Computed<Task<ChatConnectorIcon?, Error>>?

  var body: some View {
    HStack(spacing: OkouSpace.ten) {
      OkouLogoTile(size: OkouSpace.section) {
        if let icon {
          MailBatchLogo(icon: icon)
        } else {
          ConnectorLogo(icon: nil, fallback: "mail")
        }
      }
      ViewThatFits(in: .horizontal) {
        HStack(spacing: OkouSpace.md) {
          heading.fixedSize()
          Spacer(minLength: 0)
          detail.fixedSize()
        }
        VStack(alignment: .leading, spacing: OkouSpace.two) {
          heading
          detail
        }
        .fixedSize(horizontal: false, vertical: true)
      }
      .frame(maxWidth: .infinity, alignment: .leading)
      OkouIcon("chevron-right", size: OkouIconSize.inline)
        .foregroundStyle(OkouColor.mutedForeground)
        .accessibilityHidden(true)
    }
    .padding(.leading, OkouSpace.ten)
    .padding(.trailing, OkouSpace.lg)
    .padding(.vertical, OkouSpace.sm)
    .modifier(ChatCardSurface())
    .contentShape(Rectangle())
  }

  private var heading: some View {
    Text(title).font(.okou(.callout).weight(.medium)).foregroundStyle(OkouColor.foreground)
  }

  private var detail: some View {
    Text(status).font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
  }
}

private struct MailBatchLogo: View {
  @LoadableValue private var icon: Loadable<ChatConnectorIcon?>

  init(icon: Computed<Task<ChatConnectorIcon?, Error>>) {
    _icon = LoadableValue(task: icon)
  }

  var body: some View {
    ConnectorLogo(icon: icon.data ?? nil, fallback: "mail")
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
  let showsBounce: Bool
  let icon: Computed<Task<ChatConnectorIcon?, Error>>?
  @LoadableValue private var values: Loadable<[MailDraftBatchStore.Item]>
  @LoadableValue private var working: Loadable<Bool>
  @LoadableValue private var reviewLoading: Loadable<Bool>
  @LoadableValue private var batchResult: Loadable<MailDraftBatchResult?>
  @LoadableValue private var activation: Loadable<[Int]>
  @State private var showsDetails = false
  @State private var filter = Filter.all
  @State private var visibleLimit = pageSize
  @State private var selected = Set<String>()
  @State private var touched = Set<String>()
  @State private var expanded = Set<String>()
  @State private var confirmation: MailDraftBatchConfirmation?

  init(
    store: MailDraftBatchStore, link: MailDraftBatchLinkStore,
    batch: Loadable<ChatMailDraftBatch?>, showsBounce: Bool,
    icon: Computed<Task<ChatConnectorIcon?, Error>>?
  ) {
    self.store = store
    self.link = link
    self.batch = batch
    self.showsBounce = showsBounce
    self.icon = icon
    _values = LoadableValue(store.items)
    _working = LoadableValue(store.workingValue)
    _reviewLoading = LoadableValue(store.reviewLoadingValue)
    _batchResult = LoadableValue(store.resultValue)
    _activation = LoadableValue(store.activationValue)
  }

  private var items: [MailDraftBatchStore.Item] { values.data ?? [] }
  private var isWorking: Bool { working.data ?? false }
  private var isLoadingReview: Bool { reviewLoading.data ?? false }
  private var result: MailDraftBatchResult? { batchResult.data ?? nil }
  private var readyIDs: [String] { items.filter(\.isReady).map(\.id) }
  private var selectedIDs: [String] { readyIDs.filter { selected.contains($0) } }

  private var storedMembersByID: [String: ChatMailDraftBatch.Member] {
    guard case .hasData(let value?) = batch else { return [:] }
    return Dictionary(
      value.drafts.map { ($0.mailDraftId.lowercased(), $0) },
      uniquingKeysWith: { first, _ in first })
  }

  private var summaryStatus: String {
    switch batch {
    case .hasData(let value?):
      return mailBatchSummaryStatus(
        items: items, stored: value.drafts, showsBounce: showsBounce)
    case .hasData(nil):
      return String(localized: "Email batch unavailable")
    case .loading:
      return String(localized: "Loading emails…")
    case .hasError:
      return String(localized: "View details to try again")
    }
  }

  private var filtered: [MailDraftBatchStore.Item] {
    let members = storedMembersByID
    return items.filter { item in
      let status = item.summary?.status ?? members[item.id]?.status
      switch filter {
      case .all: return true
      case .draft: return status == .draft
      case .sent: return status == .sent
      }
    }
  }

  private var filteredReadyIDs: Set<String> { Set(filtered.filter(\.isReady).map(\.id)) }
  private var filteredIDs: Set<String> { Set(filtered.map(\.id)) }

  var body: some View {
    Button {
      visibleLimit = Self.pageSize
      showsDetails = true
    } label: {
      MailBatchHeader(title: store.title, status: summaryStatus, icon: icon)
    }
    .buttonStyle(.plain)
    .accessibilityIdentifier("mail-draft-batch")
    .sheet(isPresented: $showsDetails) {
      sheetContent
    }
  }

  private var sheetContent: some View {
    let rows = filtered
    let visible = rows.prefix(visibleLimit)
    return OkouApprovalSheet(title: store.title, detents: [.large]) {
      if case .hasError(let error) = batch {
        OkouLoadErrorRow(message: ChatRequestFailure.message(for: error)) { link.refresh() }
      }
      controls
      ForEach(visible) { item in
        if let card = store.cards.first(where: { $0.id == item.id }) {
          MailDraftBatchRow(
            store: store, card: card, item: item, showsBounce: showsBounce,
            selected: selection(item), expanded: expansion(item.id),
            confirmation: $confirmation,
            commandsDisabled: isWorking || confirmation != nil
          )
          .onAppear {
            if item.id == visible.last?.id && visible.count < rows.count {
              visibleLimit = visible.count + Self.pageSize
            }
          }
        }
      }
    } footer: {
      footerContent
    }
    // Stream verified headers whenever the sheet opens or the conversation reactivates them.
    .task(id: activation.data ?? []) {
      await store.refresh()
    }
    .onChange(of: readyIDs, initial: true) { _, newReady in
      syncAutoSelection(ready: newReady)
    }
    .onChange(of: filter) { visibleLimit = Self.pageSize }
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
    } message: { pending in
      if case .send(let ids) = pending,
        let summary = mailBatchConfirmationRecipients(ids: ids, items: items)
      {
        Text(verbatim: summary)
      }
    }
  }

  private var footerContent: some View {
    VStack(alignment: .trailing, spacing: OkouSpace.xs) {
      if let result, !isWorking {
        Text(verbatim: mailBatchResultSummary(result))
          .font(.okou(.footnote))
          .foregroundStyle(result.isClean ? OkouColor.mutedForeground : OkouColor.destructive)
      }
      Button {
        confirmation = .send(selectedIDs)
      } label: {
        ChatSettingsActionLabel(
          title: sendTitle, isBusy: isWorking || (isLoadingReview && selectedIDs.isEmpty))
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
      .disabled(isWorking || selectedIDs.isEmpty || confirmation != nil)
    }
  }

  private var sendTitle: LocalizedStringKey {
    if !readyIDs.isEmpty, selectedIDs.count == readyIDs.count {
      return "Send all (\(selectedIDs.count))"
    }
    return "Send selected (\(selectedIDs.count))"
  }

  /// Auto-selects ready drafts as they stream in without overriding manual user toggles.
  private func syncAutoSelection(ready: [String]) {
    let readySet = Set(ready)
    selected.formIntersection(readySet)
    for id in ready where !touched.contains(id) {
      selected.insert(id)
    }
  }

  private var confirmationTitle: String {
    switch confirmation {
    case .send(let ids):
      if ids.count == 1 { return String(localized: "Send this email?") }
      return String(localized: "Send \(ids.count) emails?")
    case .discard: return String(localized: "Discard this draft?")
    case nil: return ""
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
            store.clearResult()
            touched.formUnion(filteredReadyIDs)
            if value {
              selected.formUnion(filteredReadyIDs)
            } else {
              selected.subtract(filteredReadyIDs)
            }
          })
      )
      .disabled(isWorking || filteredReadyIDs.isEmpty || confirmation != nil)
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
        store.clearResult()
        touched.insert(item.id)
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
  let showsBounce: Bool
  @Binding var selected: Bool
  @Binding var expanded: Bool
  @Binding var confirmation: MailDraftBatchConfirmation?
  let commandsDisabled: Bool
  @LoadableValue private var hasDetailDemand: Loadable<Bool>

  init(
    store: MailDraftBatchStore, card: MailDraftCardStore, item: MailDraftBatchStore.Item,
    showsBounce: Bool, selected: Binding<Bool>, expanded: Binding<Bool>,
    confirmation: Binding<MailDraftBatchConfirmation?>, commandsDisabled: Bool
  ) {
    self.store = store
    self.card = card
    self.item = item
    self.showsBounce = showsBounce
    _selected = selected
    _expanded = expanded
    _confirmation = confirmation
    self.commandsDisabled = commandsDisabled
    _hasDetailDemand = LoadableValue(card.requested)
  }

  var body: some View {
    Section {
      Toggle(isOn: $selected) {
        VStack(alignment: .leading, spacing: OkouSpace.xs) {
          Text(verbatim: subject)
            .font(.okou(.body).weight(.medium))
          if let summary = item.summary {
            if let recipientLine = mailRecipientSummary(summary) {
              Text(verbatim: recipientLine)
                .font(.okou(.subheadline))
                .foregroundStyle(OkouColor.mutedForeground)
            }
            Text(verbatim: "\(provider(summary.provider)) · \(status(summary))")
              .font(.okou(.footnote))
              .foregroundStyle(
                showsBounce && summary.hasBounces
                  ? OkouColor.destructive : OkouColor.mutedForeground)
          }
        }
      }
      .disabled(commandsDisabled || !item.isReady)
      DisclosureGroup("Email details", isExpanded: $expanded) {
        details
      }
      .accessibilityLabel(String(localized: "Email details: \(subject)"))
      .task(id: expanded) {
        if expanded, item.draft == nil {
          await store.loadDetails(id: item.id)
        }
      }
      if let error = item.attempt.error {
        OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
      }
      rowStatusNotices
      if item.attempt.requiresReadback {
        Button("Check draft status") { Task { await store.refresh(id: item.id) } }
          .disabled(item.attempt.isWorking)
      }
    }
  }

  @ViewBuilder private var rowStatusNotices: some View {
    if hasDetailDemand.data == true {
      MailDraftBatchDetailErrorRow(store: store, card: card, id: item.id)
    }
    if item.reviewFailed, hasDetailDemand.data != true {
      OkouLoadErrorRow(message: String(localized: "Could not load email draft.")) {
        await store.refresh(id: item.id)
      }
    } else if item.reviewUnavailable {
      OkouApprovalStatusRow(
        message: String(localized: "Email draft unavailable. It was sent or deleted elsewhere."),
        icon: "mail")
    } else if item.summary == nil, !item.reviewFailed {
      OkouLoadingRow("Loading email draft…")
    }
  }

  @ViewBuilder private var details: some View {
    if let summary = item.summary {
      if showsBounce, let bounces = summary.bounces, !bounces.isEmpty {
        OkouApprovalStatusRow(
          message: mailBounceSummary(bounces), icon: "circle-alert", tone: .destructive)
      }
      OkouApprovalDetailRow(title: "Provider", value: provider(summary.provider))
      if let draft = item.draft {
        OkouApprovalDetailRow(
          title: "From", value: draft.fromName.map { "\($0) <\(draft.from)>" } ?? draft.from)
      }
      OkouApprovalDetailRow(title: "To", value: summary.to.joined(separator: ", "))
      if !summary.cc.isEmpty {
        OkouApprovalDetailRow(title: "Cc", value: summary.cc.joined(separator: ", "))
      }
      if !summary.bcc.isEmpty {
        OkouApprovalDetailRow(title: "Bcc", value: summary.bcc.joined(separator: ", "))
      }
      OkouApprovalDetailRow(title: "Subject", value: subject)
      OkouApprovalDetailRow(title: "Status", value: status(summary))
      if let draft = item.draft {
        if draft.detailAvailable {
          Text(verbatim: draft.body)
            .font(.okou(.body))
            .textSelection(.enabled)
          if !draft.attachments.isEmpty {
            OkouApprovalDetailRow(
              title: "Attachments",
              value: draft.attachments.map(\.filename).joined(separator: ", "))
          }
        }
        if let link = providerLink(draft) {
          OkouApprovalLinkRow(
            title: draft.provider == "outlook" ? "Open in Outlook" : "Open in Gmail",
            destination: link)
        }
      } else if summary.detailAvailable {
        OkouLoadingRow("Loading email message…")
      }
      if summary.needsReconnect {
        OkouApprovalStatusRow(
          message: String(localized: "Reconnect your mail account on the web to send this draft."),
          icon: "mail")
      }
      if summary.status == .draft, summary.detailAvailable {
        HStack(spacing: OkouSpace.sm) {
          Button("Discard", role: .destructive) { confirmation = .discard(item.id) }
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
            .disabled(commandsDisabled || !item.isDiscardable)
          Button("Send") { confirmation = .send([item.id]) }
            .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true))
            .disabled(commandsDisabled || !item.isReady)
        }
      }
    }
  }

  private var subject: String {
    guard let summary = item.summary else { return String(localized: "Email") }
    return summary.subject.isEmpty ? String(localized: "(No subject)") : summary.subject
  }

  private func provider(_ value: String) -> String {
    value == "outlook" ? "Outlook" : "Gmail"
  }

  private func providerLink(_ draft: ChatMailDraft) -> URL? {
    if draft.provider == "outlook" { return draft.outlookWebLink }
    return URL(string: "https://mail.google.com/mail/u/0/#drafts")
  }

  private func status(_ summary: ChatMailReviewDraft) -> String {
    if item.attempt.requiresReadback { return String(localized: "Check draft status") }
    if showsBounce, summary.hasBounces { return String(localized: "Bounced") }
    return switch summary.status {
    case .draft: String(localized: "Draft · not sent")
    case .queued: String(localized: "Queued")
    case .sending: String(localized: "Sending…")
    case .sent: String(localized: "Sent")
    case .deleted: String(localized: "Discarded")
    }
  }
}

private struct MailDraftBatchDetailErrorRow: View {
  let store: MailDraftBatchStore
  let id: String
  @LoadableValue private var phase: Loadable<ChatMailDraft?>

  init(store: MailDraftBatchStore, card: MailDraftCardStore, id: String) {
    self.store = store
    self.id = id
    _phase = LoadableValue(task: card.value, keepLast: true)
  }

  var body: some View {
    if case .hasError(let error) = phase {
      OkouLoadErrorRow(message: ChatRequestFailure.message(for: error)) {
        await store.refresh(id: id)
      }
    }
  }
}

private func mailBatchSummaryStatus(
  items: [MailDraftBatchStore.Item], stored: [ChatMailDraftBatch.Member], showsBounce: Bool
) -> String {
  let reviews = Dictionary(uniqueKeysWithValues: items.map { ($0.id, $0) })
  var sent = 0
  var queued = 0
  var unsent = 0
  var bounced = 0
  for member in stored {
    let summary = reviews[member.mailDraftId.lowercased()]?.summary
    let status = summary?.status ?? member.status
    switch status {
    case .sent: sent += 1
    case .queued: queued += 1
    case .draft: unsent += 1
    case .sending, .deleted, nil: break
    }
    if showsBounce, summary?.hasBounces == true || member.bounced == true {
      bounced += 1
    }
  }
  if unsent > 0, unsent == stored.count, bounced == 0 {
    return String(localized: "Review \(unsent) drafts", table: "MailBatch")
  }
  var parts: [String] = []
  if stored.isEmpty || sent + queued + unsent < stored.count {
    parts.append(String(localized: "\(stored.count) emails", table: "MailBatch"))
  }
  if sent > 0 { parts.append(String(localized: "\(sent) sent", table: "MailBatch")) }
  if queued > 0 { parts.append(String(localized: "\(queued) queued", table: "MailBatch")) }
  if unsent > 0 { parts.append(String(localized: "\(unsent) not sent", table: "MailBatch")) }
  if bounced > 0 { parts.append(String(localized: "\(bounced) bounced", table: "MailBatch")) }
  return parts.joined(separator: " · ")
}

private func mailBatchResultSummary(_ result: MailDraftBatchResult) -> String {
  var parts: [String] = []
  if result.succeeded > 0 {
    parts.append(String(localized: "\(result.succeeded) sent", table: "MailBatch"))
  }
  if result.queued > 0 {
    parts.append(String(localized: "\(result.queued) queued", table: "MailBatch"))
  }
  if result.failed > 0 {
    parts.append(String(localized: "\(result.failed) failed", table: "MailBatch"))
  }
  if result.awaitingConfirmation > 0 {
    parts.append(
      String(localized: "\(result.awaitingConfirmation) check status", table: "MailBatch"))
  }
  if result.notStarted > 0 {
    parts.append(String(localized: "\(result.notStarted) not sent", table: "MailBatch"))
  }
  if result.skipped > 0 {
    parts.append(String(localized: "\(result.skipped) skipped", table: "MailBatch"))
  }
  return parts.joined(separator: " · ")
}

private func mailRecipientSummary(_ summary: ChatMailReviewDraft) -> String? {
  let total = summary.to.count + summary.cc.count + summary.bcc.count
  let first: String?
  if let recipient = summary.to.first {
    first = recipient
  } else if let recipient = summary.cc.first {
    first = String(localized: "Cc \(recipient)")
  } else if let recipient = summary.bcc.first {
    first = String(localized: "Bcc \(recipient)")
  } else {
    first = nil
  }
  guard let first else { return nil }
  return total > 1 ? "\(first) +\(total - 1)" : first
}

private func mailBatchConfirmationRecipients(
  ids: [String], items: [MailDraftBatchStore.Item]
) -> String? {
  let selected = Set(ids.map { $0.lowercased() })
  let summaries = items.compactMap { item -> ChatMailReviewDraft? in
    selected.contains(item.id) ? item.summary : nil
  }
  guard !summaries.isEmpty else { return nil }
  if summaries.count == 1, let only = summaries.first {
    var lines: [String] = []
    if !only.to.isEmpty {
      lines.append(String(localized: "To: \(only.to.joined(separator: ", "))"))
    }
    if !only.cc.isEmpty {
      lines.append(String(localized: "Cc: \(only.cc.joined(separator: ", "))"))
    }
    if !only.bcc.isEmpty {
      lines.append(String(localized: "Bcc: \(only.bcc.joined(separator: ", "))"))
    }
    return lines.isEmpty ? nil : lines.joined(separator: "\n")
  }
  let recipients = summaries.compactMap(mailRecipientSummary)
  let preview = recipients.prefix(3).joined(separator: ", ")
  let extra = recipients.count > 3 ? " +\(recipients.count - 3)" : ""
  let header = String(localized: "Each recipient gets their own email.")
  return preview.isEmpty ? header : "\(header)\n\(preview)\(extra)"
}

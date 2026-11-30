import CCStateSwiftUI
import ChatData
import SwiftUI

/// Okou's email, ready to send from the phone: who it goes to, what it says, and
/// Send / Discard. Nothing leaves until the user confirms.
struct MailDraftCard: View {
  let store: MailDraftCardStore
  let loadsState: Bool

  var body: some View {
    StoreProvider(store.stateStore) { MailDraftDemandView(store: store, loadsState: loadsState) }
      .id(ObjectIdentifier(store))
  }
}

private struct MailDraftDemandView: View {
  let store: MailDraftCardStore
  let loadsState: Bool
  @LoadableValue private var requested: Loadable<Bool>
  @LoadableValue private var presentation: Loadable<MailDraftCardStore.Presentation>

  init(store: MailDraftCardStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _requested = LoadableValue(store.requested)
    _presentation = LoadableValue(store.presentation)
  }

  private var current: MailDraftCardStore.Presentation {
    presentation.data ?? MailDraftCardStore.Presentation()
  }

  var body: some View {
    content
      // Deactivation drops the read's demand, so every activation is a new load request,
      // including one whose inactive state this row never rendered.
      .task(id: loadsState && current.isActive ? current.activation : 0) {
        if loadsState { await store.load() }
      }
  }

  @ViewBuilder private var content: some View {
    switch requested {
    case .hasData(true): MailDraftValueView(store: store, attempt: current.attempt)
    case .loading, .hasData(false):
      MailDraftCardContent(store: store, attempt: current.attempt, phase: .loading)
    case .hasError(let error):
      MailDraftCardContent(store: store, attempt: current.attempt, phase: .hasError(error))
    }
  }
}

private struct MailDraftValueView: View {
  let store: MailDraftCardStore
  let attempt: MailDraftCardStore.Attempt
  @LoadableValue private var draft: Loadable<ChatMailDraft?>

  init(store: MailDraftCardStore, attempt: MailDraftCardStore.Attempt) {
    self.store = store
    self.attempt = attempt
    _draft = LoadableValue(task: store.value, keepLast: true)
  }

  var body: some View { MailDraftCardContent(store: store, attempt: attempt, phase: draft) }
}

private struct MailDraftCardContent: View {
  let store: MailDraftCardStore
  let attempt: MailDraftCardStore.Attempt
  let phase: Loadable<ChatMailDraft?>
  @ScaledMetric(relativeTo: .subheadline) private var summaryHeight: CGFloat = 80
  @State private var showsDetails = false
  @State private var confirmsSend = false
  @State private var confirmsDiscard = false

  private var draft: ChatMailDraft? { phase.data.flatMap { $0 } }
  private var isLoading: Bool { phase.state == .loading }

  var body: some View {
    Button {
      showsDetails = true
    } label: {
      HStack(spacing: OkouSpace.md) {
        ChatCardHeader(title: summaryTitle, icon: "mail", titleLineLimit: 1) {
          Text(summarySubtitle).lineLimit(1)
          if let draft {
            Text(statusText(draft)).lineLimit(1)
          }
        }
        OkouIcon("chevron-right", size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.mutedForeground)
          .accessibilityHidden(true)
      }
      .padding(.horizontal, OkouSpace.lg)
      .frame(maxWidth: .infinity, alignment: .leading)
      .frame(height: summaryHeight)
      .modifier(ChatCardSurface())
      .contentShape(Rectangle())
    }
    .buttonStyle(.plain)
    .disabled(draft == nil && isLoading)
    .sheet(isPresented: $showsDetails) {
      NavigationStack {
        ScrollView {
          details.padding(OkouSpace.lg)
        }
        .navigationTitle("Email")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { OkouCloseToolbarItem { showsDetails = false } }
      }
      .okouSheetBackground()
    }
    .accessibilityIdentifier("mail-draft-\(store.id)")
  }

  private var summaryTitle: String {
    if let draft {
      return draft.subject.isEmpty ? String(localized: "(No subject)") : draft.subject
    }
    if isLoading { return String(localized: "Loading email draft…") }
    return String(localized: "Email draft unavailable")
  }

  private var summarySubtitle: String {
    if let draft { return recipients(draft) }
    return phase.error == nil ? "" : String(localized: "View details to try again")
  }

  private var details: some View {
    VStack(alignment: .leading, spacing: OkouSpace.md) {
      if let draft = draft {
        ChatCardHeader(
          title: draft.subject.isEmpty ? String(localized: "(No subject)") : draft.subject,
          icon: "mail"
        ) {
          Text(verbatim: recipients(draft)).lineLimit(2)
          Text(statusText(draft))
        }
        if draft.detailAvailable {
          Text(draft.body)
            .font(.okou(.subheadline))
            .foregroundStyle(OkouColor.foreground)
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
          if !draft.attachments.isEmpty {
            Label(
              "\(draft.attachments.count) attachments", okouSymbol: "file",
              iconSize: OkouIconSize.inline
            )
            .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
          }
        }
        if draft.needsReconnect {
          Text("Reconnect your mail account on the web to send this draft.")
            .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
        }
        actions(draft)
      } else if case .hasData(nil) = phase {
        ChatCardHeader(title: String(localized: "Email draft unavailable"), icon: "mail") {
          Text("It was sent or deleted elsewhere.")
        }
      } else if case .hasError(let error) = phase {
        OkouLoadErrorRow(message: ChatRequestFailure.message(for: error)) {
          await store.refresh()
        }
      } else {
        OkouLoadingRow("Loading email draft…")
      }
      if let error = attempt.error {
        Text(error).font(.okou(.caption)).foregroundStyle(OkouColor.destructive)
      }
      if attempt.requiresReadback && phase.error == nil {
        Button("Check draft status") { Task { await store.refresh() } }
          .disabled(attempt.isWorking || isLoading)
      }
    }
    .buttonStyle(ChatCardButtonStyle())
    .sensoryFeedback(.success, trigger: attempt.sentCount)
    .confirmationDialog(
      "Send this email?", isPresented: $confirmsSend, titleVisibility: .visible
    ) {
      Button("Send") { Task { await store.send() } }
      Button("Cancel", role: .cancel) {}
    } message: {
      if let draft = draft { Text(verbatim: recipients(draft)) }
    }
    .confirmationDialog(
      "Discard this draft?", isPresented: $confirmsDiscard, titleVisibility: .visible
    ) {
      Button("Discard", role: .destructive) { Task { await store.discard() } }
      Button("Cancel", role: .cancel) {}
    }
  }

  @ViewBuilder private func actions(_ draft: ChatMailDraft) -> some View {
    if draft.status == .draft && draft.detailAvailable {
      HStack(spacing: OkouSpace.md) {
        Button {
          confirmsSend = true
        } label: {
          HStack(spacing: OkouSpace.xs) {
            if attempt.isWorking { ProgressView().controlSize(.mini) }
            Text("Send")
          }
        }
        .buttonStyle(ChatCardButtonStyle(emphasis: .primary))
        .disabled(
          attempt.isWorking || isLoading || attempt.requiresReadback || draft.needsReconnect
            || draft.to.isEmpty
        )
        .accessibilityIdentifier("mail-draft-send")
        Button("Discard", role: .destructive) { confirmsDiscard = true }
          .disabled(attempt.isWorking || isLoading || attempt.requiresReadback)
        if let link = providerLink(draft) {
          Link(draft.provider == "outlook" ? "Outlook" : "Gmail", destination: link)
        }
      }
    }
  }

  private func providerLink(_ draft: ChatMailDraft) -> URL? {
    if draft.provider == "outlook" { return draft.outlookWebLink }
    return URL(string: "https://mail.google.com/mail/u/0/#drafts")
  }

  private func recipients(_ draft: ChatMailDraft) -> String {
    var parts = [String(localized: "To: \(draft.to.joined(separator: ", "))")]
    if !draft.cc.isEmpty {
      parts.append(String(localized: "Cc: \(draft.cc.joined(separator: ", "))"))
    }
    return parts.joined(separator: " · ")
  }

  private func statusText(_ draft: ChatMailDraft) -> String {
    if attempt.requiresReadback { return String(localized: "Check draft status") }
    return switch draft.status {
    case .draft: String(localized: "Draft · not sent")
    case .sending: String(localized: "Sending…")
    case .sent: String(localized: "Sent")
    case .deleted: String(localized: "Discarded")
    }
  }
}

import CCState
import CCStateSwiftUI
import ChatData
import SwiftUI

/// Okou's email, ready to send from the phone: who it goes to, what it says, and
/// Send / Discard. Nothing leaves until the user confirms.
struct MailDraftCard: View {
  let store: MailDraftCardStore
  let bounceEnabled: Computed<Bool>
  let loadsState: Bool

  var body: some View {
    StoreProvider(store.stateStore) {
      MailDraftDemandView(
        store: store, bounceEnabled: bounceEnabled, loadsState: loadsState)
    }
    .id(ObjectIdentifier(store))
  }
}

private struct MailDraftDemandView: View {
  let store: MailDraftCardStore
  let loadsState: Bool
  @LoadableValue private var requested: Loadable<Bool>
  @LoadableValue private var presentation: Loadable<MailDraftCardStore.Presentation>
  @LoadableValue private var bounceEnabled: Loadable<Bool>

  init(store: MailDraftCardStore, bounceEnabled: Computed<Bool>, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _requested = LoadableValue(store.requested)
    _presentation = LoadableValue(store.presentation)
    _bounceEnabled = LoadableValue(bounceEnabled)
  }

  private var current: MailDraftCardStore.Presentation {
    presentation.data ?? MailDraftCardStore.Presentation()
  }

  private var showsBounce: Bool { bounceEnabled.data == true }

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
    case .hasData(true):
      MailDraftValueView(store: store, attempt: current.attempt, showsBounce: showsBounce)
    case .loading, .hasData(false):
      MailDraftCardContent(
        store: store, attempt: current.attempt, showsBounce: showsBounce, phase: .loading)
    case .hasError(let error):
      MailDraftCardContent(
        store: store, attempt: current.attempt, showsBounce: showsBounce, phase: .hasError(error))
    }
  }
}

private struct MailDraftValueView: View {
  let store: MailDraftCardStore
  let attempt: MailDraftCardStore.Attempt
  let showsBounce: Bool
  @LoadableValue private var draft: Loadable<ChatMailDraft?>
  @LoadableStatus<ChatMailDraft?> private var draftStatus: LoadableState

  init(store: MailDraftCardStore, attempt: MailDraftCardStore.Attempt, showsBounce: Bool) {
    self.store = store
    self.attempt = attempt
    self.showsBounce = showsBounce
    _draftStatus = LoadableStatus(task: store.value)
    _draft = LoadableValue(task: store.value, keepLast: true)
  }

  var body: some View {
    MailDraftCardContent(
      store: store, attempt: attempt, showsBounce: showsBounce, phase: draft,
      retrying: draftStatus == .loading)
  }
}

private struct MailDraftCardContent: View {
  let store: MailDraftCardStore
  let attempt: MailDraftCardStore.Attempt
  let showsBounce: Bool
  let phase: Loadable<ChatMailDraft?>
  var retrying = false
  @State private var showsDetails = false
  @State private var confirmsSend: ChatMailDraft?
  @State private var confirmsDiscard = false

  private var draft: ChatMailDraft? { phase.data.flatMap { $0 } }
  private var isLoading: Bool { phase.state == .loading }

  private var timedOut: Bool {
    guard let error = phase.error as? APIClientError else { return false }
    return error.statusCode == 409 && error.serverCode == "GMAIL_DRAFT_READ_TIMEOUT"
  }

  private var retryButton: some View {
    Button {
      Task { await store.refresh() }
    } label: {
      Text("Try again")
        .opacity(retrying ? 0 : 1)
        .overlay {
          if retrying { ProgressView().controlSize(.small).tint(OkouColor.primaryForeground) }
        }
    }
    .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true))
    .fixedSize()
    .disabled(retrying || attempt.isWorking)
  }

  private var timeoutMessage: String {
    retrying
      ? String(localized: "Loading email draft…")
      : String(localized: "Gmail took too long to respond.")
  }

  private var summary: some View {
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: summaryTitle, icon: "mail", subtitle: summarySubtitle,
        status: summaryStatus, showsDisclosure: draft != nil || !isLoading
      )
    }
    .buttonStyle(.plain)
    .disabled(draft == nil && isLoading)
  }

  var body: some View {
    Group {
      if timedOut {
        HStack(spacing: OkouSpace.md) {
          Button {
            showsDetails = true
          } label: {
            ChatCardHeader(title: String(localized: "Couldn’t load draft"), icon: "mail") {
              Text(timeoutMessage)
            }
          }
          .buttonStyle(.plain)
          retryButton
        }
        .padding(OkouSpace.md)
        .modifier(ChatCardSurface())
      } else {
        summary
      }
    }
    .sheet(isPresented: $showsDetails, onDismiss: dismissReview) {
      OkouApprovalSheet(title: String(localized: "Email")) {
        detailSections
      } footer: {
        footerActions
      }
      .sensoryFeedback(.success, trigger: attempt.sentCount)
      .confirmationDialog(
        "Send this email?",
        isPresented: Binding(get: { confirmsSend != nil }, set: { if !$0 { confirmsSend = nil } }),
        titleVisibility: .visible, presenting: confirmsSend
      ) { draft in
        Button("Send") {
          let target = MailSendTarget(
            id: store.id, summary: ChatMailReviewDraft(draft: draft), draft: draft)
          Task { await store.send(reviewed: target) }
        }
        Button("Cancel", role: .cancel) {}
      } message: { draft in
        Text(verbatim: recipients(draft))
      }
      .confirmationDialog(
        "Discard this draft?", isPresented: $confirmsDiscard, titleVisibility: .visible
      ) {
        Button("Discard", role: .destructive) { Task { await store.discard() } }
        Button("Cancel", role: .cancel) {}
      }
    }
    .accessibilityIdentifier("mail-draft-\(store.id)")
  }

  private var summaryTitle: String {
    if let draft {
      return draft.subject.isEmpty ? String(localized: "(No subject)") : draft.subject
    }
    return String(localized: "Email")
  }

  private var summarySubtitle: String? {
    draft.map(recipients)
  }

  private var summaryStatus: String {
    if let draft { return statusText(draft) }
    if isLoading { return String(localized: "Loading email draft…") }
    if phase.error != nil { return String(localized: "View details to try again") }
    return String(localized: "Email draft unavailable")
  }

  @ViewBuilder private var detailSections: some View {
    if let error = attempt.error {
      Section {
        OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
      }
    }
    if let draft = draft {
      if showsBounce, let bounces = draft.bounces, !bounces.isEmpty {
        Section {
          OkouApprovalStatusRow(
            message: mailBounceSummary(bounces), icon: "circle-alert", tone: .destructive)
        }
      } else if draft.status == .sent {
        Section {
          OkouApprovalStatusRow(
            message: String(localized: "Sent"), icon: "circle-check", tone: .success)
        }
      } else if draft.status == .queued {
        Section {
          OkouApprovalStatusRow(
            message: String(localized: "Queued to send"), icon: "clock", tone: .muted)
        }
      } else if draft.status == .deleted {
        Section {
          OkouApprovalStatusRow(
            message: String(localized: "Discarded"), icon: "circle-x", tone: .muted)
        }
      }
      Section {
        OkouApprovalDetailRow(
          title: "To", value: draft.to.joined(separator: ", "))
        if !draft.cc.isEmpty {
          OkouApprovalDetailRow(title: "Cc", value: draft.cc.joined(separator: ", "))
        }
        OkouApprovalDetailRow(
          title: "Subject",
          value: draft.subject.isEmpty ? String(localized: "(No subject)") : draft.subject)
        OkouApprovalDetailRow(title: "Status", value: statusText(draft))
        if draft.detailAvailable, !draft.attachments.isEmpty {
          OkouApprovalDetailRow(
            title: "Attachments",
            value: draft.attachments.count == 1
              ? String(localized: "1 file")
              : String(localized: "\(draft.attachments.count) files"))
        }
      } footer: {
        if draft.needsReconnect {
          Text("Reconnect your mail account on the web to send this draft.").okouSectionNote()
        }
      }
      if draft.detailAvailable {
        Section {
          Text(verbatim: draft.body)
            .font(.okou(.body))
            .foregroundStyle(OkouColor.foreground)
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
        } header: {
          Text("Message").okouSectionHeader()
        }
      }
      if let link = providerLink(draft) {
        Section {
          OkouApprovalLinkRow(
            title: draft.provider == "outlook" ? "Open in Outlook" : "Open in Gmail",
            destination: link)
        }
      }
    } else if timedOut {
      Section {
        VStack(spacing: OkouSpace.md) {
          OkouIcon("clock", size: OkouIconSize.inline)
            .foregroundStyle(OkouColor.mutedForeground)
          Text("Couldn’t load draft").font(.okou(.callout).weight(.medium))
          Text(timeoutMessage).foregroundStyle(OkouColor.mutedForeground)
          retryButton
        }
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        .padding(.vertical, OkouSpace.lg)
      }
    } else if case .hasData(nil) = phase {
      Section {
        OkouApprovalStatusRow(
          message: String(localized: "Email draft unavailable. It was sent or deleted elsewhere."),
          icon: "mail", tone: .muted)
      }
    } else if case .hasError(let error) = phase {
      Section {
        OkouLoadErrorRow(message: ChatRequestFailure.message(for: error)) {
          await store.refresh()
        }
      }
    } else {
      Section {
        OkouLoadingRow("Loading email draft…")
      }
    }
  }

  private func dismissReview() {
    store.dismissGmailReview()
  }

  @ViewBuilder private var footerActions: some View {
    if let prompt = attempt.gmailReview, prompt.batchID == nil {
      GmailSendReviewFooter(prompt: prompt, card: store)
        .id(prompt.id)
    } else if attempt.requiresReadback && phase.error == nil && !attempt.isReviewingGmail {
      Button("Check draft status") { Task { await store.refresh() } }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(attempt.isWorking || isLoading)
    } else if let draft = draft, draft.status == .draft && draft.detailAvailable {
      HStack(spacing: OkouSpace.sm) {
        Button("Discard", role: .destructive) { confirmsDiscard = true }
          .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
          .disabled(attempt.isWorking || isLoading || attempt.requiresReadback)
        Button {
          confirmsSend = draft
        } label: {
          ChatSettingsActionLabel(title: "Send", isBusy: attempt.isWorking)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
        .disabled(
          attempt.isWorking || isLoading || attempt.requiresReadback || draft.needsReconnect
            || (draft.to.isEmpty && draft.cc.isEmpty && draft.bcc.isEmpty)
        )
        .accessibilityIdentifier("mail-draft-send")
      }
    } else {
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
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
    if showsBounce, draft.hasBounces { return String(localized: "Bounced") }
    return switch draft.status {
    case .draft: String(localized: "Draft · not sent")
    case .queued: String(localized: "Queued")
    case .sending: String(localized: "Sending…")
    case .sent: String(localized: "Sent")
    case .deleted: String(localized: "Discarded")
    }
  }
}

func mailBounceSummary(_ bounces: [ChatMailDraft.Bounce]) -> String {
  let recipients = bounces.map(\.recipient).joined(separator: ", ")
  if bounces.count == 1 {
    return String(localized: "Bounced for \(recipients)")
  }
  return String(localized: "Bounced for \(bounces.count) recipients: \(recipients)")
}

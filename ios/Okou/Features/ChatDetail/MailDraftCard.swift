import CCState
import CCStateSwiftUI
import ChatData
import SwiftUI

/// Okou's email, ready to send from the phone: who it goes to, what it says, and
/// Send / Discard. Nothing leaves until the user confirms.
struct MailDraftCard: View {
  let store: MailDraftCardStore
  let loadsState: Bool

  var body: some View {
    StoreProvider(store.stateStore) {
      MailDraftDemandView(
        store: store, loadsState: loadsState)
    }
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
    case .hasData(true):
      MailDraftValueView(store: store, attempt: current.attempt)
    case .loading, .hasData(false):
      MailDraftCardContent(
        store: store, attempt: current.attempt, phase: .loading)
    case .hasError(let error):
      MailDraftCardContent(
        store: store, attempt: current.attempt, phase: .hasError(error))
    }
  }
}

private struct MailDraftValueView: View {
  let store: MailDraftCardStore
  let attempt: MailDraftCardStore.Attempt
  @LoadableValue private var draft: Loadable<ChatMailDraft?>
  @LoadableValue private var reviewsGmail: Loadable<Bool>
  @LoadableStatus<ChatMailDraft?> private var draftStatus: LoadableState

  init(store: MailDraftCardStore, attempt: MailDraftCardStore.Attempt) {
    self.store = store
    self.attempt = attempt
    _reviewsGmail = LoadableValue(store.gmailReviewEnabled)
    _draftStatus = LoadableStatus(task: store.value)
    _draft = LoadableValue(task: store.value, keepLast: true)
  }

  var body: some View {
    MailDraftCardContent(
      store: store, attempt: attempt, phase: draft,
      retrying: draftStatus == .loading, reviewsGmail: reviewsGmail.data == true)
  }
}

private struct MailDraftCardContent: View {
  let store: MailDraftCardStore
  let attempt: MailDraftCardStore.Attempt
  let phase: Loadable<ChatMailDraft?>
  var retrying = false
  var reviewsGmail = false
  @State private var showsDetails = false
  @State private var confirmsSend: ChatMailDraft?
  @State private var confirmsDiscard = false

  private var draft: ChatMailDraft? { phase.data.flatMap { $0 } }
  private var isLoading: Bool { phase.state == .loading }

  private var usesGmailReviewLayout: Bool {
    guard reviewsGmail, let draft, draft.provider == "gmail", draft.gmailReview == .ready,
      draft.detailAvailable
    else { return false }
    return draft.status == .draft || draft.status == .sent
  }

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
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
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
          .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
          retryButton
        }
        .padding(OkouSpace.md)
        .modifier(ChatCardSurface())
      } else {
        summary
      }
    }
    .sheet(isPresented: $showsDetails, onDismiss: dismissReview) {
      OkouApprovalSheet(
        title: usesGmailReviewLayout && draft?.status == .draft
          ? String(localized: "Draft") : String(localized: "Email"),
        detents: usesGmailReviewLayout ? [.large] : [.medium, .large]
      ) {
        detailSections
      } footer: {
        MailDraftFooter(notices: [attempt.sendNotice].compactMap { $0 }) {
          footerActions
        }
      }
      .sensoryFeedback(.success, trigger: attempt.sentCount)
      .onChange(of: reviewsGmail) { confirmsSend = nil }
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
    if case .inline(let error) = attempt.error {
      Section {
        OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
      }
    }
    if let draft = draft {
      if let bounces = draft.bounces, !bounces.isEmpty {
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
            message: statusText(draft), icon: "circle-x", tone: .muted)
        }
      }
      if usesGmailReviewLayout {
        GmailDraftMessage(draft: draft)
      } else {
        detailFields(draft)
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

  @ViewBuilder private func detailFields(_ draft: ChatMailDraft) -> some View {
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
      GmailAttachmentNotice(draft: draft, reviewsGmail: reviewsGmail)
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
  }

  private func dismissReview() {
    store.dismissGmailReview()
  }

  @ViewBuilder private var footerActions: some View {
    if let prompt = attempt.gmailReview, prompt.batchID == nil {
      GmailSendReviewFooter(prompt: prompt, card: store)
        .id(prompt.id)
    } else if let draft, draft.gmailReview == .approval {
      Button(String(localized: "Review access", table: "MailBatch")) {
        Task { await store.requestRead(draft) }
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(attempt.isWorking || isLoading)
    } else if attempt.requiresReadback && phase.error == nil && !attempt.isReviewingGmail {
      Button("Check draft status") { Task { await store.refresh() } }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(attempt.isWorking || isLoading)
    } else if let draft, usesGmailReviewLayout, draft.status == .draft {
      GmailDraftActions(
        card: store, draft: draft, isWorking: attempt.isWorking,
        disabled: retrying || isLoading || attempt.requiresReadback)
    } else if let draft = draft, draft.status == .draft && draft.detailAvailable {
      HStack(spacing: OkouSpace.sm) {
        Button(
          draft.gmailReview == .ready
            ? String(localized: "Move to Trash", table: "MailBatch") : String(localized: "Discard"),
          role: .destructive
        ) {
          if draft.gmailReview == .ready {
            let target = MailSendTarget(
              id: store.id, summary: ChatMailReviewDraft(draft: draft), draft: draft)
            Task { await store.discard(reviewed: target) }
          } else {
            confirmsDiscard = true
          }
        }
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
    if draft.gmailReview != nil {
      return draft.gmailURL
    }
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
    if let status = draft.gmailReview?.reviewNotice { return status }
    if attempt.requiresReadback { return String(localized: "Check draft status") }
    if draft.hasBounces { return String(localized: "Bounced") }
    return switch draft.status {
    case .draft: String(localized: "Draft · not sent")
    case .queued: String(localized: "Queued")
    case .sending: String(localized: "Sending…")
    case .sent: String(localized: "Sent")
    case .deleted: String(localized: "Discarded")
    }
  }
}

/// Only a failure arriving while this sheet is open should appear. Reopening a draft
/// or refreshing its status must not replay an earlier send's feedback.
struct MailDraftFooter<Actions: View>: View {
  let notices: [MailSendNotice]
  var batchID: String?
  @ViewBuilder let actions: () -> Actions
  @State private var visible: MailSendNotice?

  var body: some View {
    VStack(spacing: OkouSpace.sm) {
      if let visible {
        ChatFeedbackSurface(
          message: visible.message, icon: "circle-alert", showsDismiss: false,
          autoDismissAfter: .seconds(6), action: {},
          dismiss: { if self.visible?.id == visible.id { self.visible = nil } }
        )
        .id(visible.id)
      }
      actions()
    }
    .onChange(of: notices) { previous, current in
      let seen = Set(previous.map(\.id))
      visible = current.last { $0.batchID == batchID && !seen.contains($0.id) }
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

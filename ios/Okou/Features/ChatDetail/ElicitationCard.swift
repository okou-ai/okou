import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

struct ElicitationUnavailableCard: View {
  var body: some View {
    ChatCardSummary(
      title: String(localized: "Action unavailable"), icon: "circle-alert",
      subtitle: nil, status: nil, showsDisclosure: false)
  }
}

struct ElicitationCard: View {
  let store: ElicitationStore
  let loadsState: Bool
  var isQuestion = false
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.graph) {
      ElicitationCardPhase(store: store, loadsState: loadsState, isQuestion: isQuestion)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { store.refresh() }
    }
    .accessibilityElement(children: .contain)
    .accessibilityIdentifier("elicitation-card")
  }
}

private struct ElicitationCardPhase: View {
  let store: ElicitationStore
  let loadsState: Bool
  let isQuestion: Bool
  @LoadableValue private var presentation: Loadable<ElicitationStore.Presentation>

  init(store: ElicitationStore, loadsState: Bool, isQuestion: Bool) {
    self.isQuestion = isQuestion
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if let state = presentation.data {
      if state.submitted && isQuestion {
        EmptyView()
      } else if state.submitted {
        ChatCardSummary(
          title: store.form.heading, icon: "circle-check", subtitle: store.form.source,
          status: String(localized: "Response submitted"), showsDisclosure: false)
      } else if loadsState && state.active {
        ElicitationReview(store: store, state: state, isQuestion: isQuestion)
      } else {
        ChatCardSummary(
          title: store.form.heading, icon: "file-text", subtitle: store.form.source,
          status: String(localized: "Checking request…"), showsDisclosure: false)
      }
    } else {
      ElicitationUnavailableCard()
    }
  }
}

extension ChatElicitation {
  fileprivate var heading: String {
    title ?? (message.isEmpty ? String(localized: "Review and answer this form") : message)
  }

  var inlineChoice: Field? {
    guard fields.count == 1, let field = fields.first, field.required,
      case .single(let options) = field.kind, options.count <= 4
    else { return nil }
    return field
  }
}

private struct ElicitationReview: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  let store: ElicitationStore
  let state: ElicitationStore.Presentation
  let isQuestion: Bool
  @LoadableValue private var receipt: Loadable<Bool>
  @State private var editing = false
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize

  init(store: ElicitationStore, state: ElicitationStore.Presentation, isQuestion: Bool) {
    self.isQuestion = isQuestion
    self.store = store
    self.state = state
    _receipt = LoadableValue(task: store.receipt)
  }

  private var form: ChatElicitation { state.pending?.form ?? store.form }
  private var opensSheet: Bool { !form.fields.isEmpty && form.inlineChoice == nil }

  private var pending: Bool {
    !state.working && !state.unconfirmed && receipt.data == false
  }

  var body: some View {
    Group {
      if state.confirmation == .unavailable {
        ElicitationUnavailableCard()
      } else if case .saved(let callback) = state.confirmation {
        savedDecision(callback)
      } else if let grant = form.grant {
        grantCard(grant)
      } else if form.requiresMemberConfirmation && state.pending == nil {
        if receipt.state == .loading {
          ChatCardSummary(
            title: String(localized: "Loading request…"), icon: "file-text",
            subtitle: nil, status: nil, showsDisclosure: false)
        } else {
          status
        }
      } else if let approval = state.googleApproval {
        WorkspaceApprovalCard(
          form: form, approval: approval, state: state, pending: pending, gmailIcon: store.gmailIcon
        ) { choice in
          respond(.accept, choice: choice)
        } status: {
          status
        }
      } else if opensSheet {
        Button {
          editing = true
        } label: {
          ChatCardSummary(
            title: form.heading, icon: "file-text", subtitle: form.source, status: summaryStatus)
        }
        .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
        .accessibilityHint("Review and answer this form")
        .accessibilityIdentifier("elicitation-review")
      } else {
        inlineCard
      }
    }
    .sheet(isPresented: $editing) { editor }
    .onChange(of: state.confirmation) { _, _ in editing = false }
    .onChange(of: receipt.data, initial: true) { _, submitted in
      if submitted == true {
        editing = false
        store.confirmReceipt()
      }
    }
  }

  private func grantCard(_ grant: ChatElicitation.Grant) -> some View {
    let gmail = WorkspaceApprovalAction.isGmail(grant.slug)
    let app = gmail ? String(localized: "Gmail") : grant.slug
    let action =
      gmail ? WorkspaceApprovalAction.gmailName(grant.toolName) ?? grant.toolName : grant.toolName
    return ChatActionCard {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        ChatCardHeader(
          title: String(
            localized: "Allow “\(action)” in \(app)?", table: "ElicitationFeedback"
          ),
          icon: "file-text"
        ) {
          Text(
            "This covers every action with this name across all your accounts and chats in this workspace.",
            tableName: "ElicitationFeedback")
        }
        PermissionDurationPicker(
          selection: Binding(get: { state.duration }, set: { store.setDuration($0) })
        ).disabled(state.working || state.unconfirmed)
        if let error = state.error { Text(verbatim: error).foregroundStyle(OkouColor.destructive) }
      }
    } actions: {
      if pending, state.pending != nil {
        VStack(spacing: OkouSpace.xs) {
          Button {
            respond(.accept)
          } label: {
            Text("Allow and continue", tableName: "ElicitationFeedback")
          }
          .buttonStyle(ChatCardButtonStyle(emphasis: .primary))
          Button {
            respond(.decline)
          } label: {
            Text("Don't allow", tableName: "ElicitationFeedback")
          }
        }
      } else {
        status
      }
    }
  }

  private func savedDecision(_ callback: ChatMemberConfirmation.Callback) -> some View {
    ChatActionCard {
      ChatCardHeader(title: store.form.heading, icon: "file-text") {
        if let error = state.error { Text(verbatim: error).foregroundStyle(OkouColor.destructive) }
      }
    } actions: {
      if pending {
        Button {
          requireAIDataSharing { Task { await store.notify(callback) } }
        } label: {
          if callback.refused {
            Text("Tell Okou I declined", tableName: "ElicitationFeedback")
          } else {
            Text("Tell Okou I approved", tableName: "ElicitationFeedback")
          }
        }
      } else {
        status
      }
    }
  }

  private var summaryStatus: String? {
    if state.working { return String(localized: "Submitting…") }
    if receipt.data == true { return String(localized: "Response submitted") }
    if state.unconfirmed || receipt.error != nil { return String(localized: "Check status") }
    if receipt.state == .loading { return String(localized: "Checking request…") }
    return form.title == nil ? nil : form.message
  }

  private var inlineCard: some View {
    ChatActionCard {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        if let title = form.title {
          ChatCardHeader(title: title, icon: "file-text") {
            if let source = form.source { Text(verbatim: source) }
          }
        } else if let source = form.source {
          Text(verbatim: source).font(.okou(.body))
        }
        prompt
        if pending, let choice = form.inlineChoice {
          ElicitationField(store: store, state: state, field: choice)
        }
        if pending, let error = state.error {
          Text(verbatim: error).foregroundStyle(OkouColor.destructive)
        }
      }
    } actions: {
      if pending {
        VStack(spacing: OkouSpace.xs) {
          Button("Submit") { respond(.accept) }
            .buttonStyle(ChatCardButtonStyle(emphasis: .primary))
            .accessibilityIdentifier("elicitation-primary")
          let layout =
            dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: OkouSpace.xs))
            : AnyLayout(HStackLayout(spacing: OkouSpace.xs))
          layout { alternativeActions }
        }
      } else {
        status
      }
    }
  }

  private var editor: some View {
    OkouApprovalSheet(
      title: form.title ?? String(localized: "Review and answer this form"), detents: [.large]
    ) {
      Section {
        if let source = form.source { OkouApprovalDetailRow(title: "Source", value: source) }
        prompt
      } footer: {
        if !form.requiresMemberConfirmation {
          Text(
            "Responses are sent in this chat. Don’t enter passwords or other secrets.",
            tableName: "ElicitationFeedback"
          )
          .okouSectionNote()
        }
      }
      if pending {
        ForEach(form.fields) { field in
          Section { ElicitationField(store: store, state: state, field: field) }
        }
        Section { alternativeActions }
      }
    } footer: {
      if pending {
        if let error = state.error {
          Text(verbatim: error).foregroundStyle(OkouColor.destructive)
        } else if !state.issues.isEmpty {
          Text("Check the highlighted fields.", tableName: "ElicitationFeedback").foregroundStyle(
            OkouColor.destructive)
        }
        Button("Submit") { respond(.accept) }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
          .accessibilityIdentifier("elicitation-submit")
      } else {
        status
      }
    }
  }

  @ViewBuilder private var prompt: some View {
    if let context = form.toolContext {
      Text(verbatim: context).font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
    }
    Text(verbatim: form.message)
      .font(.okou(.body))
      .fixedSize(horizontal: false, vertical: true)
      .textSelection(.enabled)
  }

  @ViewBuilder private var alternativeActions: some View {
    if isQuestion {
      Button {
        respond(.decline)
      } label: {
        Text("Skip", tableName: "ElicitationFeedback")
      }
      .accessibilityIdentifier("elicitation-skip")
    } else {
      Button("Decline to answer") { respond(.decline) }
        .accessibilityIdentifier("elicitation-decline")
      Button("Cancel request") { respond(.cancel) }
        .accessibilityIdentifier("elicitation-cancel")
    }
  }

  @ViewBuilder private var status: some View {
    if state.working {
      OkouLoadingRow("Submitting…")
    } else if receipt.state == .loading {
      OkouLoadingRow("Checking request…")
    } else if receipt.data == true {
      Text("Response submitted")
    } else if let code = (receipt.error as? APIClientError)?.statusCode,
      [400, 403, 404].contains(code)
    {
      Text("Action unavailable")
    } else {
      VStack(spacing: OkouSpace.sm) {
        if state.unconfirmed {
          Text(
            "Couldn’t confirm your response. Check status before trying again.",
            tableName: "ElicitationFeedback")
        } else {
          Text("Couldn’t check this request.", tableName: "ElicitationFeedback")
        }
        Button("Check status") { store.refresh() }
      }
    }
  }

  private func respond(_ action: ChatElicitation.Action, choice: ChatElicitation.Option? = nil) {
    let member = state.pending
    requireAIDataSharing {
      Task { await store.respond(action, member: member, choice: choice, isQuestion: isQuestion) }
    }
  }
}

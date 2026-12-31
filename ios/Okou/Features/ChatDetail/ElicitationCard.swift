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

  private var form: ChatElicitation { store.form }
  private var opensSheet: Bool { !form.fields.isEmpty && form.inlineChoice == nil }

  private var pending: Bool {
    !state.working && !state.unconfirmed && receipt.data == false
  }

  var body: some View {
    Group {
      if opensSheet {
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
    .onChange(of: receipt.data, initial: true) { _, submitted in
      if submitted == true {
        editing = false
        store.confirmReceipt()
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
        Text(
          "Responses are sent in this chat. Don’t enter passwords or other secrets.",
          tableName: "ElicitationFeedback"
        )
        .okouSectionNote()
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

  private func respond(_ action: ChatElicitation.Action) {
    requireAIDataSharing {
      Task { await store.respond(action, isQuestion: isQuestion) }
    }
  }
}

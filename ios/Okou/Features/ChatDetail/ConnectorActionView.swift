import CCState
import CCStateSwiftUI
import ChatData
import SafariServices
import SwiftUI

struct ConnectorConfirmationLogo: View {
  let attemptID: String
  let approvals: ApprovalCardRegistry?

  var body: some View {
    if let approvals {
      StoreProvider(approvals.stateStore) {
        ConnectorConfirmationLogoValue(read: approvals.confirmationIcon(attemptID))
      }
      .id(attemptID)
    } else {
      OkouIcon("link", size: OkouIconSize.inline)
    }
  }
}

private struct ConnectorConfirmationLogoValue: View {
  @LoadableValue private var icon: Loadable<ChatConnectorConfirmationIcon?>
  @ScaledMetric(relativeTo: .body) private var side = OkouIconSize.inline

  init(read: Computed<Task<ChatConnectorConfirmationIcon?, Error>>) {
    _icon = LoadableValue(task: read)
  }

  var body: some View {
    let value = icon.data ?? nil
    if case .catalog(let catalog) = value {
      ConnectorLogo(icon: catalog, fallback: "link", pointSize: OkouIconSize.inline)
    } else if case .customPNG(let bytes) = value, let image = UIImage(data: bytes) {
      Image(uiImage: image).renderingMode(.original).resizable().scaledToFit()
        .frame(width: side, height: side)
    } else {
      OkouIcon("link", size: OkouIconSize.inline)
    }
  }
}

struct ConnectorActionCard: View {
  let action: ChatConnectorAction
  let store: ConnectorActionStore
  let loadsState: Bool
  private let read: ConnectorActionRead

  init(action: ChatConnectorAction, store: ConnectorActionStore, loadsState: Bool) {
    self.action = action
    self.store = store
    self.loadsState = loadsState
    read = store.resources.read(action)
  }

  var body: some View {
    StoreProvider(read.store) {
      ConnectorActionDemandCard(action: action, store: store, read: read, loadsState: loadsState)
    }.id(ObjectIdentifier(read))
  }
}

private struct ConnectorActionDemandCard: View {
  let action: ChatConnectorAction
  let store: ConnectorActionStore
  let read: ConnectorActionRead
  let loadsState: Bool
  @LoadableValue private var requested: Loadable<Bool>

  init(
    action: ChatConnectorAction, store: ConnectorActionStore, read: ConnectorActionRead,
    loadsState: Bool
  ) {
    self.action = action
    self.store = store
    self.read = read
    self.loadsState = loadsState
    _requested = LoadableValue(read.requested)
  }

  var body: some View {
    Group {
      if action.kind == .unavailable {
        ConnectorActionCardContent(action: action, store: store, state: .unavailable)
      } else if requested.data == true {
        ConnectorActionResourceCard(action: action, store: store, read: read)
      } else {
        ConnectorActionCardContent(action: action, store: store, state: .loading)
      }
    }
    .task(id: loadsState) { if loadsState { _ = await read.result() } }
  }
}

private struct ConnectorActionResourceCard: View {
  let action: ChatConnectorAction
  let store: ConnectorActionStore
  @LoadableValue private var status: Loadable<ChatConnectorStatus?>

  init(action: ChatConnectorAction, store: ConnectorActionStore, read: ConnectorActionRead) {
    self.action = action
    self.store = store
    _status = LoadableValue(task: read.value)
  }

  var body: some View {
    ConnectorActionCardContent(action: action, store: store, state: state)
  }

  private var state: ConnectorActionCardContent.State {
    switch status {
    case .loading: return .loading
    case .hasError: return .failed
    case .hasData(let value):
      return value.map(ConnectorActionCardContent.State.ready) ?? .unavailable
    }
  }
}

private struct ConnectorActionCardContent: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  enum State {
    case loading, unavailable, failed
    case ready(ChatConnectorStatus)
  }

  let action: ChatConnectorAction
  let store: ConnectorActionStore
  let state: State
  /// The authorization attempt and confirmed notices, kept in the workspace session's Store.
  @ResolvedValue private var resolvedPresentation: ConnectorActionStore.Presentation?

  init(action: ChatConnectorAction, store: ConnectorActionStore, state: State) {
    self.action = action
    self.store = store
    self.state = state
    _resolvedPresentation = ResolvedValue(store.presentationValue)
  }

  var body: some View {
    Button {
      let displayed: ChatConnectorStatus? =
        if case .ready(let status) = state { status } else { nil }
      requireAIDataSharing { store.activate(action, displayed: displayed) }
    } label: {
      ChatCardSummary(
        title: title, icon: "link", subtitle: account, status: summaryStatus,
        showsDisclosure: canActivate)
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .disabled(!canActivate)
    .accessibilityIdentifier("connector-action-card")
  }

  private var title: String {
    switch state {
    case .loading: return String(localized: "Connector")
    case .unavailable: return String(localized: "Action unavailable")
    case .failed: return String(localized: "Connection details unavailable")
    case .ready(let status): return status.label
    }
  }

  private var account: String? {
    guard case .ready(let status) = state else { return nil }
    return status.account?.label
  }

  private var summaryStatus: String? {
    if case .ready(let status) = state, status.connected,
      let notice = resolvedPresentation?.notices[action.id]
    {
      return notice.message
    }
    switch state {
    case .loading: return String(localized: "Loading connector…")
    case .unavailable:
      return String(localized: "This action no longer matches an available connector in this chat.")
    case .failed: return String(localized: "Review connection")
    case .ready(let status): return button(status)
    }
  }

  private var canActivate: Bool {
    guard let resolvedPresentation, resolvedPresentation.active == nil else { return false }
    switch state {
    case .loading, .unavailable: return false
    case .failed: return true
    case .ready(let status): return !complete(status)
    }
  }

  private func complete(_ status: ChatConnectorStatus) -> Bool {
    guard status.connected else { return false }
    let confirmed = resolvedPresentation?.notices[action.id]?.confirmed == true
    switch action.kind {
    case .reconnect: return confirmed
    case .memberApproval: return status.memberAccessAllowed && confirmed
    case .connect: return action.callbackPrompt == nil || confirmed
    default: return true
    }
  }
  private func button(_ status: ChatConnectorStatus) -> String {
    if complete(status) { return String(localized: "Connected") }
    if status.account?.scopeMismatch == true {
      return String(localized: "Review permissions", table: "Connectors")
    }
    if let account = status.account, !account.ready { return String(localized: "Reconnect") }
    switch action.kind {
    case .memberApproval:
      return status.memberAccessAllowed
        ? String(localized: "Continue")
        : String(localized: "Review permissions", table: "Connectors")
    case .reconnect: return String(localized: "Reconnect")
    case .connect where status.connected: return String(localized: "Continue")
    default:
      return status.account == nil ? String(localized: "Connect") : String(localized: "Reconnect")
    }
  }
}

struct ConnectorAuthorizationSheet: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  @Bindable var flow: ConnectorAuthorizationFlow
  let store: ConnectorActionStore

  var body: some View {
    NavigationStack {
      Form {
        Section {
          HStack {
            if let icon = flow.status.builtin?.icon {
              OkouLogoTile(size: OkouControl.logoTile) { ConnectorLogo(icon: icon) }
            }
            Text(flow.status.label).font(.okou(.headline))
          }
          if let account = flow.status.account {
            LabeledContent("Account", value: account.label).textSelection(.enabled)
            if let identity = account.externalEmail ?? account.externalUsername
              ?? account.externalId, identity != account.label
            {
              LabeledContent("Service account", value: identity).textSelection(.enabled)
            }
          }
        } footer: {
          if flow.action.isMemberApproval {
            if !flow.memberAccessAllowed {
              Text("Allow across your chats.")
                .okouSectionNote()
            }
          } else if case .reconnect = flow.action.kind {
            Text("Reconnect this exact account to continue.").okouSectionNote()
          } else if let description = flow.status.builtin?.description {
            Text(description).okouSectionNote()
          } else {
            Text("Connect this account to make it available in your account settings.")
              .okouSectionNote()
          }
        }
        if flow.action.isMemberApproval && !flow.memberAccessAllowed {
          Section {
            PermissionDurationPicker(selection: $flow.duration).disabled(flow.busy)
          }
        }
        if let changes = flow.scopeChanges {
          if !changes.addedScopes.isEmpty {
            Section(String(localized: "New permissions", table: "Connectors")) {
              ForEach(changes.addedScopes, id: \.self) { Text($0).textSelection(.enabled) }
            }
          }
          if !changes.removedScopes.isEmpty {
            Section(String(localized: "Removed permissions", table: "Connectors")) {
              ForEach(changes.removedScopes, id: \.self) { Text($0).textSelection(.enabled) }
            }
          }
        }
        if flow.needsConnection {
          if flow.status.builtin != nil, showsMethodDetails {
            Section {
              if flow.availableMethods.count > 1 {
                Picker("Method", selection: $flow.methodID) {
                  ForEach(flow.availableMethods) { method in
                    Text(method.label).tag(method.id)
                  }
                }
                .okouValuePicker().disabled(flow.busy || flow.waiting)
              }
              if let description = flow.method?.description {
                Text(description).font(.okou(.footnote))
              }
              ForEach(flow.method?.manualFields ?? []) { field in
                credential(field.label, key: field.id, secret: field.inputType == "password")
                  .disabled(flow.busy || flow.waiting)
              }
              ForEach(flow.method?.startOptions ?? []) { option in
                Picker(
                  option.label,
                  selection: Binding(
                    get: { flow.options[option.id] ?? option.defaultValue ?? "" },
                    set: { flow.options[option.id] = $0 })
                ) {
                  ForEach(option.options, id: \.value) { Text($0.label).tag($0.value) }
                }
                .okouValuePicker()
                .disabled(flow.busy || flow.waiting)
              }
              if flow.status.builtin?.connectNotice == "google-security-warning" {
                Text(
                  "Google may show a security warning for this connection. Review the requested access before continuing."
                )
                .font(.okou(.footnote))
              }
            } header: {
              Text(methodSectionTitle).okouSectionHeader()
            }
          } else if let custom = flow.status.custom, !custom.usesBrowserAuthorization {
            Section {
              ForEach(custom.fields) { field in
                credential(field.label, key: field.key, secret: field.kind == "secret")
                  .disabled(flow.busy || flow.waiting)
                if let description = field.description { Text(description).font(.okou(.footnote)) }
              }
            } header: {
              Text("Connection details").okouSectionHeader()
            }
          }
        }
        if flow.waiting {
          Section {
            if let code = flow.session?.userCode {
              LabeledContent("Verification code", value: code).textSelection(.enabled)
            }
            if flow.isExternalCode {
              SecureField("Authorization code", text: $flow.code)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            } else {
              Label("Waiting for authorization…", okouSymbol: "clock")
            }
            if let url = flow.session?.authorizationUrl ?? flow.session?.verificationUriComplete
              ?? flow.session?.verificationUri
            {
              Button("Open authorization page") { flow.browserURL = url }
                .disabled(flow.busy)
            }
          } header: {
            Text("Finish authorization").okouSectionHeader()
          }
        }
        if let error = flow.error {
          Section {
            OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
          }
        }
        if let notice = flow.notice {
          Section {
            OkouApprovalStatusRow(message: notice, icon: "info", tone: .muted)
          }
        }
      }
      .okouGroupedBackground()
      .listSectionSpacing(OkouSpace.lg)
      .safeAreaInset(edge: .bottom, spacing: 0) {
        OkouSheetActionDock {
          Button {
            requireAIDataSharing { store.submit() }
          } label: {
            ChatSettingsActionLabel(title: confirmationTitle, isBusy: flow.busy)
          }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
          .disabled(!flow.canSubmit)
          .accessibilityIdentifier("connector-confirm")
        }
      }
      .navigationTitle(flow.action.isMemberApproval ? Text("Account") : Text("Connect service"))
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        OkouCloseToolbarItem { store.cancel() }
      }
      .onChange(of: flow.methodID) { _, _ in
        flow.values = [:]
        flow.options = [:]
      }
    }
    .presentationDetents([.medium, .large])
    .presentationDragIndicator(.visible)
    .okouSheetBackground()
  }
  private var showsMethodDetails: Bool {
    flow.availableMethods.count > 1 || flow.method?.description != nil
      || flow.method?.manualFields.isEmpty == false || flow.method?.startOptions.isEmpty == false
      || flow.status.builtin?.connectNotice != nil
  }
  private var methodSectionTitle: LocalizedStringKey {
    flow.availableMethods.count > 1 ? "Connection method" : "Connection details"
  }
  private var confirmationTitle: LocalizedStringKey {
    if flow.busy {
      if flow.operatedID != nil || flow.action.isMemberApproval { return "Continuing chat…" }
      return flow.isExternalCode ? "Submitting code…" : "Connecting…"
    }
    if flow.operatedID != nil { return "Retry continuation" }
    if flow.action.isMemberApproval {
      return flow.memberAccessAllowed ? "Continue" : "Allow"
    }
    if flow.isExternalCode { return "Submit code" }
    if flow.needsConnection { return flow.status.account == nil ? "Connect" : "Reconnect" }
    return "Confirm and continue"
  }

  @ViewBuilder private func credential(_ label: String, key: String, secret: Bool) -> some View {
    let value = Binding(get: { flow.values[key] ?? "" }, set: { flow.values[key] = $0 })
    if secret {
      SecureField(label, text: value).textInputAutocapitalization(.never).autocorrectionDisabled()
    } else {
      TextField(label, text: value).textInputAutocapitalization(.never).autocorrectionDisabled()
    }
  }
}

struct ConnectorSafariView: UIViewControllerRepresentable {
  let url: URL
  let onDone: () -> Void
  func makeCoordinator() -> Coordinator { Coordinator(onDone: onDone) }
  func makeUIViewController(context: Context) -> SFSafariViewController {
    let controller = SFSafariViewController(url: url)
    controller.delegate = context.coordinator
    return controller
  }
  func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
  final class Coordinator: NSObject, SFSafariViewControllerDelegate {
    let onDone: () -> Void
    init(onDone: @escaping () -> Void) { self.onDone = onDone }
    func safariViewControllerDidFinish(_ controller: SFSafariViewController) { onDone() }
  }
}

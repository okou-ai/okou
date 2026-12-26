import CCState
import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// Owns the Link Wallet status read and explicit continuation after hosted Link consent/approval.
@MainActor
final class WalletActionStore {
  enum Status: Equatable, Sendable {
    case connect(ChatWalletConnectStatus)
    case approve(ChatWalletSpendStatus)
    case passthrough
  }

  struct Presentation: Equatable {
    var isActive = false
    var isWorking = false
    var continued = false
    var error: String?
  }

  private struct Attempt: Equatable {
    var isWorking = false
    var continued = false
    var error: String?
  }

  let action: ChatWalletAction
  let stateStore: CCState.Store
  let presentation: Computed<Presentation>
  private let active = CCState.State(false)
  private let attempt = CCState.State(Attempt())
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let thread: ChatThread
  private let commands: ChatCommands
  private let client: APIClient
  private let didFail: @MainActor (Error) -> Void
  private let didContinue: @MainActor () async -> Void
  private let didRetainInteraction: @MainActor (WalletActionStore) -> Void
  private var readTask: Task<Status, Error>?
  private var operation: Task<Void, Never>?
  private var generation = UUID()
  private var closed = false

  var isActive: Bool { value(of: active) }

  init(
    action: ChatWalletAction, thread: ChatThread, commands: ChatCommands, client: APIClient,
    graph: CCState.Store, didFail: @escaping @MainActor (Error) -> Void,
    didContinue: @escaping @MainActor () async -> Void,
    didRetainInteraction: @escaping @MainActor (WalletActionStore) -> Void = { _ in }
  ) {
    self.action = action
    self.thread = thread
    self.commands = commands
    self.client = client
    stateStore = graph
    self.didFail = didFail
    self.didContinue = didContinue
    self.didRetainInteraction = didRetainInteraction
    let revision = revision
    reload = Command { context in try context.set(revision, update: { $0 + 1 }) }
    let active = active
    let attempt = attempt
    presentation = Computed { get in
      let isActive = try get(active)
      let current = try get(attempt)
      return Presentation(
        isActive: isActive, isWorking: current.isWorking, continued: current.continued,
        error: current.error)
    }
  }

  lazy var status = makeStatus()

  private func makeStatus() -> Computed<Task<Status, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let threadID = thread.id
      let task = Task<Status, Error> { @MainActor [action, weak self] in
        do {
          try Task.checkCancellation()
          let value: Status
          switch action.kind {
          case .connect:
            if let oauthState = action.oauthState {
              value = .connect(try await client.walletConnectStatus(state: oauthState))
            } else {
              value = .passthrough
            }
          case .approve:
            value = .approve(
              try await client.walletSpendStatus(
                threadID: threadID, approvalURL: action.originalURL))
          case .continue:
            value = .passthrough
          }
          try Task.checkCancellation()
          try signal.checkCancellation()
          return value
        } catch {
          if let self, !closed, !Task.isCancelled, !signal.isCancelled { didFail(error) }
          throw error
        }
      }
      readTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  func activate() {
    guard !closed, !isActive else { return }
    write(active, true)
  }

  func invalidate() {
    guard !closed else { return }
    readTask?.cancel()
    do { try stateStore.set(reload) } catch { didFail(error) }
  }

  func refresh() async {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return }
    update { $0.error = nil }
    invalidate()
    do { _ = try await read() } catch {}
  }

  func continueAfterConnect() async {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return }
    didRetainInteraction(self)
    update {
      $0.isWorking = true
      $0.error = nil
    }
    let generation = generation
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      defer {
        if self.generation == generation {
          update { $0.isWorking = false }
          operation = nil
        }
      }
      do {
        invalidate()
        let current = try await read()
        try checkOwner(generation)
        guard case .connect(let connect) = current,
          connect.status == .authorized,
          let authID = connect.authorizationId
        else { return }
        let prompt = String(localized: "I connected Link Wallet. Please continue.")
        _ = try await commands.send(
          thread: thread, text: prompt, clientEventID: authID.lowercased())
        try checkOwner(generation)
        update { $0.continued = true }
        await didContinue()
      } catch is CancellationError {
      } catch {
        guard !closed, self.generation == generation, !Task.isCancelled else { return }
        update { $0.error = ChatRequestFailure.message(for: error) }
        didFail(error)
      }
    }
    operation = task
    await task.value
  }

  private func read() async throws -> Status {
    let generation = generation
    try checkOwner(generation)
    let task = try stateStore.get(status)
    let result = await task.result
    try checkOwner(generation)
    return try result.get()
  }

  private func checkOwner(_ generation: UUID) throws {
    try Task.checkCancellation()
    guard !closed, isActive, self.generation == generation else { throw CancellationError() }
  }

  func deactivate() {
    write(active, false)
    generation = UUID()
    readTask?.cancel()
    readTask = nil
    operation?.cancel()
    operation = nil
    update { $0.isWorking = false }
  }

  func close() {
    closed = true
    deactivate()
    do { try stateStore.set(lifetime, false) } catch { didFail(error) }
  }

  private func value<Value>(of signal: Signal<Value>) -> Value {
    do { return try stateStore.get(signal) } catch {
      preconditionFailure("Cannot read wallet card graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update wallet card graph: \(error)")
    }
  }

  private func update(_ mutation: (inout Attempt) -> Void) {
    var next = value(of: attempt)
    mutation(&next)
    write(attempt, next)
  }

  isolated deinit {
    readTask?.cancel()
    operation?.cancel()
  }
}

struct WalletActionCard: View {
  let store: WalletActionStore
  let loadsState: Bool
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.stateStore) {
      WalletActionCardPhase(store: store, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { Task { await store.refresh() } }
    }
    .accessibilityElement(children: .contain)
  }
}

private struct WalletActionCardPhase: View {
  let store: WalletActionStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<WalletActionStore.Presentation>

  init(store: WalletActionStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, let current = presentation.data, current.isActive {
      WalletActionCardValue(store: store, presentation: current)
    } else {
      WalletActionCardContent(
        action: store.action, status: nil, loading: true,
        presentation: WalletActionStore.Presentation(),
        loadError: nil, continueConnect: {}, refresh: {})
    }
  }
}

private struct WalletActionCardValue: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  let store: WalletActionStore
  let presentation: WalletActionStore.Presentation
  @LoadableValue private var value: Loadable<WalletActionStore.Status>

  init(store: WalletActionStore, presentation: WalletActionStore.Presentation) {
    self.store = store
    self.presentation = presentation
    _value = LoadableValue(task: store.status, keepLast: true)
  }

  var body: some View {
    WalletActionCardContent(
      action: store.action, status: value.error == nil ? value.data : nil,
      loading: value.state == .loading, presentation: presentation,
      loadError: value.error.map(ChatRequestFailure.message(for:)),
      continueConnect: {
        if await requireAIDataSharing.allows() { await store.continueAfterConnect() }
      }, refresh: store.refresh)
  }
}

private struct WalletActionCardContent: View {
  let action: ChatWalletAction
  let status: WalletActionStore.Status?
  let loading: Bool
  let presentation: WalletActionStore.Presentation
  let loadError: String?
  let continueConnect: () async -> Void
  let refresh: () async -> Void
  @State private var showsDetails = false
  @State private var opensProvider = false

  private var error: String? { loadError ?? presentation.error }

  var body: some View {
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: title, icon: "coins", subtitle: action.hostname, status: summaryStatus
      )
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityIdentifier("wallet-action-card")
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(title: title) {
        if let error {
          Section {
            OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
          }
        } else if let banner = statusBanner {
          Section {
            OkouApprovalStatusRow(
              message: banner.message, icon: banner.icon, tone: banner.tone)
          }
        }
        Section {
          OkouApprovalDetailRow(title: "Provider", value: action.hostname)
          OkouApprovalDetailRow(title: "Status", value: summaryStatus)
        } footer: {
          Text(explanationText).okouSectionNote()
        }
      } footer: {
        footerActions
      }
      .sheet(isPresented: $opensProvider) {
        ConnectorSafariView(url: action.originalURL) {
          opensProvider = false
          Task { await refresh() }
        }
      }
    }
  }

  private var title: String {
    switch action.kind {
    case .connect: String(localized: "Connect Link Wallet")
    case .approve: String(localized: "Approve purchase")
    case .continue: String(localized: "Continue with Link")
    }
  }

  private var explanationText: String {
    switch action.kind {
    case .connect:
      String(
        localized:
          "Opens Link to authorize wallet access. Each purchase still requires separate approval.")
    case .approve:
      String(
        localized:
          "Opens Link to review and approve this purchase. Approval authorizes payment credentials only."
      )
    case .continue:
      String(localized: "Opens the payment provider page to finish verification.")
    }
  }

  private struct StatusBanner {
    let message: String
    let icon: String
    let tone: OkouApprovalStatusRow.Tone
  }

  private var statusBanner: StatusBanner? {
    if presentation.continued {
      return StatusBanner(
        message: String(localized: "Authorized · Chat continued"), icon: "circle-check",
        tone: .success)
    }
    switch status {
    case .connect(let value):
      switch value.status {
      case .authorized:
        return StatusBanner(
          message: String(localized: "Link Wallet connected"), icon: "circle-check", tone: .success)
      case .expired:
        return StatusBanner(
          message: String(localized: "Authorization link expired"), icon: "circle-alert",
          tone: .muted)
      case .failed:
        return StatusBanner(
          message: String(localized: "Authorization failed"), icon: "circle-alert",
          tone: .destructive)
      default: return nil
      }
    case .approve(let value):
      switch value.status {
      case .approved:
        return StatusBanner(
          message: String(localized: "Approval recorded · Continuing…"), icon: "circle-check",
          tone: .success)
      case .continued:
        return StatusBanner(
          message: String(localized: "Approved · Chat continued"), icon: "circle-check",
          tone: .success)
      case .stopped:
        return StatusBanner(
          message: String(localized: "Approval recorded"), icon: "circle-check", tone: .success)
      default: return nil
      }
    case .passthrough, nil: return nil
    }
  }

  private var summaryStatus: String {
    if presentation.isWorking { return String(localized: "Continuing chat…") }
    if loading { return String(localized: "Checking status…") }
    if error != nil { return String(localized: "Check wallet status") }
    if presentation.continued { return String(localized: "Authorized · Chat continued") }
    switch status {
    case .connect(let value):
      switch value.status {
      case .authorized: return String(localized: "Authorized · Continue chat")
      case .pending: return String(localized: "Waiting for authorization")
      case .expired: return String(localized: "Expired")
      case .failed: return String(localized: "Authorization failed")
      case .unavailable: return String(localized: "Review in Link")
      }
    case .approve(let value):
      switch value.status {
      case .pending: return String(localized: "Waiting for approval")
      case .approved: return String(localized: "Approved · Continuing")
      case .continued: return String(localized: "Approved · Chat continued")
      case .stopped: return String(localized: "Approval recorded")
      case .unavailable: return String(localized: "Open in Link")
      }
    case .passthrough, nil:
      return action.kind == .approve
        ? String(localized: "Open in Link") : String(localized: "Review in Link")
    }
  }

  @ViewBuilder private var footerActions: some View {
    if loading {
      OkouLoadingRow("Checking status…")
    } else if case .connect(let connect) = status, connect.status == .authorized,
      !presentation.continued
    {
      Button {
        Task { await continueConnect() }
      } label: {
        ChatSettingsActionLabel(title: "Continue chat", isBusy: presentation.isWorking)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(presentation.isWorking)
      .accessibilityIdentifier("wallet-continue")
    } else if case .connect(let connect) = status,
      connect.status == .expired || connect.status == .failed || presentation.continued
    {
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    } else if case .approve(let spend) = status,
      spend.status == .approved || spend.status == .continued || spend.status == .stopped
    {
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    } else {
      let buttonTitle: LocalizedStringKey =
        switch action.kind {
        case .connect: "Connect Link Wallet"
        case .approve: "Approve on Link"
        case .continue: "Continue on provider"
        }
      Button(buttonTitle) { opensProvider = true }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
        .accessibilityIdentifier("wallet-open-provider")
    }
  }
}

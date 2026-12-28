import CCState
import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// Owns the subscription usage read and idempotent reset action for one chat card.
@MainActor
final class SubscriptionResetStore {
  struct Presentation: Equatable {
    var isActive = false
    var isWorking = false
    var outcome: String?
    var error: String?
  }

  private struct Attempt: Equatable {
    var isWorking = false
    var outcome: String?
    var error: String?
  }

  let action: ChatSubscriptionResetAction
  let stateStore: CCState.Store
  let presentation: Computed<Presentation>
  private let active = CCState.State(false)
  private let attempt = CCState.State(Attempt())
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let client: APIClient
  private let didFail: @MainActor (Error) -> Void
  private var readTask: Task<PersonalSubscription?, Error>?
  private var operation: Task<Void, Never>?
  private var generation = UUID()
  private var closed = false

  var isActive: Bool { value(of: active) }

  init(
    action: ChatSubscriptionResetAction, client: APIClient, graph: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.action = action
    self.client = client
    stateStore = graph
    self.didFail = didFail
    let revision = revision
    reload = Command { context in try context.set(revision, update: { $0 + 1 }) }
    let active = active
    let attempt = attempt
    presentation = Computed { get in
      let isActive = try get(active)
      let current = try get(attempt)
      return Presentation(
        isActive: isActive, isWorking: current.isWorking, outcome: current.outcome,
        error: current.error)
    }
  }

  lazy var account = makeAccount()

  private func makeAccount() -> Computed<Task<PersonalSubscription?, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let task = Task<PersonalSubscription?, Error> { @MainActor [action, weak self] in
        do {
          try Task.checkCancellation()
          let value = try await client.personalSubscription(id: action.accountID)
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

  func confirmReset() async {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return }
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
        let current = try await read()
        try checkOwner(generation)
        guard let current, current.type == PersonalSubscriptionType.codex.rawValue,
          current.subscriptionResetSupported == true, !current.needsReconnect,
          (current.subscriptionResetCredits ?? 0) > 0
        else {
          throw ChatError.invalidContract("This subscription is not eligible for a usage reset.")
        }
        let outcome = try await PersonalSubscriptionService(client: client).reset(
          id: action.accountID, idempotencyKey: action.idempotencyKey)
        try checkOwner(generation)
        update { $0.outcome = outcome }
        invalidate()
        _ = try await read()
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

  private func read() async throws -> PersonalSubscription? {
    let generation = generation
    try checkOwner(generation)
    let task = try stateStore.get(account)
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
      preconditionFailure("Cannot read subscription reset graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update subscription reset graph: \(error)")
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

struct SubscriptionResetCard: View {
  let store: SubscriptionResetStore
  let loadsState: Bool

  var body: some View {
    StoreProvider(store.stateStore) {
      SubscriptionResetCardPhase(store: store, loadsState: loadsState)
    }
    .accessibilityElement(children: .contain)
  }
}

private struct SubscriptionResetCardPhase: View {
  let store: SubscriptionResetStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<SubscriptionResetStore.Presentation>

  init(store: SubscriptionResetStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, let current = presentation.data, current.isActive {
      SubscriptionResetCardValue(store: store, presentation: current)
    } else {
      SubscriptionResetCardContent(
        action: store.action, account: nil, loading: true,
        presentation: SubscriptionResetStore.Presentation(),
        loadError: nil, confirm: {}, refresh: {})
    }
  }
}

private struct SubscriptionResetCardValue: View {
  let store: SubscriptionResetStore
  let presentation: SubscriptionResetStore.Presentation
  @LoadableValue private var value: Loadable<PersonalSubscription?>

  init(store: SubscriptionResetStore, presentation: SubscriptionResetStore.Presentation) {
    self.store = store
    self.presentation = presentation
    _value = LoadableValue(task: store.account, keepLast: true)
  }

  var body: some View {
    SubscriptionResetCardContent(
      action: store.action, account: value.data ?? nil, loading: value.state == .loading,
      presentation: presentation,
      loadError: value.error.map(ChatRequestFailure.message(for:)),
      confirm: store.confirmReset, refresh: store.refresh
    )
  }
}

private struct SubscriptionResetCardContent: View {
  let action: ChatSubscriptionResetAction
  let account: PersonalSubscription?
  let loading: Bool
  let presentation: SubscriptionResetStore.Presentation
  let loadError: String?
  let confirm: () async -> Void
  let refresh: () async -> Void
  @State private var showsDetails = false

  private var error: String? { loadError ?? presentation.error }
  private var canReset: Bool {
    guard presentation.outcome == nil, !loading, error == nil, let account else { return false }
    return account.type == PersonalSubscriptionType.codex.rawValue
      && account.subscriptionResetSupported == true && !account.needsReconnect
      && (account.subscriptionResetCredits ?? 0) > 0
  }

  var body: some View {
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: String(localized: "Reset subscription usage"), icon: "refresh-cw",
        subtitle: identityLabel, status: summaryStatus
      )
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityIdentifier("subscription-reset-card")
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(
        title: String(localized: "Reset usage")
      ) {
        if let error {
          Section {
            OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
          }
        } else if let outcomeText = outcomeMessage {
          Section {
            OkouApprovalStatusRow(
              message: outcomeText,
              icon: presentation.outcome == "reset" ? "circle-check" : "info",
              tone: presentation.outcome == "reset" ? .success : .muted)
          }
        }
        if let account {
          Section {
            if let type = PersonalSubscriptionType(rawValue: account.type) {
              OkouApprovalDetailRow(
                title: "Provider", value: type == .codex ? "Codex" : providerTitle(type))
            }
            if let identity = identityLabel {
              OkouApprovalDetailRow(title: "Account", value: identity)
            }
            if let plan = account.planType, !plan.isEmpty {
              OkouApprovalDetailRow(title: "Plan", value: plan.capitalized)
            }
            if let credits = account.subscriptionResetCredits {
              OkouApprovalDetailRow(
                title: "Reset credits", value: String(localized: "\(credits) remaining"))
            }
          } footer: {
            if account.needsReconnect {
              Text("Reconnect this subscription in Settings before resetting usage.")
                .okouSectionNote()
            } else if account.subscriptionResetSupported != true {
              Text("This subscription does not support usage resets.").okouSectionNote()
            } else if account.subscriptionResetCredits == nil {
              Text("Reset credits unavailable", tableName: "Subscriptions").okouSectionNote()
            } else {
              SubscriptionResetCreditExpiry(account: account).okouSectionNote()
            }
          }
          let meters = account.displayUsageWindows.filter { $0.window.remaining != nil }
          if !meters.isEmpty {
            Section {
              ForEach(meters) { window in
                if let remaining = window.window.remaining {
                  OkouUsageMeter(
                    title: usageTitle(for: window.kind),
                    remaining: remaining,
                    resetsAt: window.window.resetAt.flatMap { $0 > .now ? $0 : nil })
                }
              }
            } header: {
              Text("Current usage").okouSectionHeader()
            } footer: {
              SubscriptionUsageUpdatedAt(account: account).okouSectionNote()
            }
          }
        } else if !loading && error == nil {
          Section {
            OkouApprovalStatusRow(
              message: String(localized: "This subscription is no longer available."),
              icon: "circle-alert", tone: .muted)
          }
        }
        Section {
          OkouApprovalLinkRow(title: "View on Web", destination: action.originalURL)
        }
      } footer: {
        footerActions
      }
    }
  }

  private var identityLabel: String? {
    account?.accountEmail ?? account?.workspaceName
  }

  private func usageTitle(for kind: PersonalSubscription.UsageWindowKind) -> LocalizedStringKey {
    switch kind {
    case .fiveHour: "5-hour window"
    case .weekly: "Weekly window"
    case .model(let label): "\(label) weekly limit"
    }
  }

  private var outcomeMessage: String? {
    switch presentation.outcome {
    case "reset": String(localized: "Subscription usage window reset.")
    case "nothingToReset": String(localized: "Nothing to reset right now.")
    case "noCredit": String(localized: "No reset credits remaining.")
    case "alreadyRedeemed": String(localized: "This reset link was already redeemed.")
    default: nil
    }
  }

  private var summaryStatus: String {
    if presentation.isWorking { return String(localized: "Resetting usage…") }
    if loading { return String(localized: "Loading subscription…") }
    if error != nil { return String(localized: "Check subscription status") }
    if let outcomeMessage { return outcomeMessage }
    guard let account else { return String(localized: "Subscription unavailable") }
    if account.needsReconnect { return String(localized: "Reconnect required") }
    if account.subscriptionResetSupported != true { return String(localized: "Reset unsupported") }
    guard let credits = account.subscriptionResetCredits else {
      return String(localized: "Reset credits unavailable", table: "Subscriptions")
    }
    if credits == 0 {
      return String(localized: "No reset credits remaining")
    }
    return String(localized: "Review usage reset")
  }

  @ViewBuilder private var footerActions: some View {
    if loading {
      OkouLoadingRow("Loading subscription…")
    } else if canReset {
      Button {
        Task { await confirm() }
      } label: {
        ChatSettingsActionLabel(title: "Reset usage", isBusy: presentation.isWorking)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(presentation.isWorking)
      .accessibilityIdentifier("subscription-reset-confirm")
    } else if error != nil {
      Button("Check status") { Task { await refresh() } }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(presentation.isWorking)
    } else {
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    }
  }
}

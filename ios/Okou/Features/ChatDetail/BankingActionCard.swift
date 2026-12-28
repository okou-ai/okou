import CCState
import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// Owns the Banking access status read, connect session launch, account grant and continuation.
@MainActor
final class BankingActionStore {
  struct Presentation: Equatable {
    var isActive = false
    var isWorking = false
    var connectURL: URL?
    var continued = false
    var error: String?
  }

  private struct Attempt: Equatable {
    var isWorking = false
    var connectURL: URL?
    var continued = false
    var error: String?
  }

  let action: ChatBankingAction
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
  private let didRetainInteraction: @MainActor (BankingActionStore) -> Void
  private let callbackID = UUID().uuidString.lowercased()
  private var readTask: Task<ChatBankingWorkspaceStatus, Error>?
  private var operation: Task<Void, Never>?
  private var generation = UUID()
  private var closed = false

  var isActive: Bool { value(of: active) }

  init(
    action: ChatBankingAction, thread: ChatThread, commands: ChatCommands, client: APIClient,
    graph: CCState.Store, didFail: @escaping @MainActor (Error) -> Void,
    didContinue: @escaping @MainActor () async -> Void,
    didRetainInteraction: @escaping @MainActor (BankingActionStore) -> Void = { _ in }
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
        isActive: isActive, isWorking: current.isWorking, connectURL: current.connectURL,
        continued: current.continued, error: current.error)
    }
  }

  lazy var status = makeStatus()

  private func makeStatus() -> Computed<Task<ChatBankingWorkspaceStatus, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let task = Task<ChatBankingWorkspaceStatus, Error> { @MainActor [weak self] in
        do {
          try Task.checkCancellation()
          let value = try await client.bankingAccessStatus()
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

  func clearConnectURL() {
    update { $0.connectURL = nil }
  }

  func startConnect(mode: String, institutionLoginId: String? = nil) async {
    await runOperation { [self] in
      let session = try await client.createBankingConnectSession(
        mode: mode, institutionLoginId: institutionLoginId)
      try checkOwner(generation)
      update { $0.connectURL = session.url }
      invalidate()
    }
  }

  func saveGrant(accountIDs: [String], duration: ChatBankingGrantDuration) async {
    guard !accountIDs.isEmpty else { return }
    await runOperation { [self] in
      _ = try await client.saveBankingGrant(
        accountIDs: accountIDs, duration: duration, purpose: action.reason)
      try checkOwner(generation)
      invalidate()
      _ = try await read()
      try checkOwner(generation)
      _ = try await commands.send(
        thread: thread, text: action.callbackPrompt, clientEventID: callbackID)
      try checkOwner(generation)
      update { $0.continued = true }
      await didContinue()
    }
  }

  func revokeGrant() async {
    await runOperation { [self] in
      _ = try await client.revokeBankingGrant()
      try checkOwner(generation)
      invalidate()
      _ = try await read()
    }
  }

  func continueChat() async {
    await runOperation { [self] in
      _ = try await commands.send(
        thread: thread, text: action.callbackPrompt, clientEventID: callbackID)
      try checkOwner(generation)
      update { $0.continued = true }
      await didContinue()
    }
  }

  private func runOperation(_ body: @escaping @MainActor () async throws -> Void) async {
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
        try await body()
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

  private func read() async throws -> ChatBankingWorkspaceStatus {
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
      preconditionFailure("Cannot read banking card graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update banking card graph: \(error)")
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

struct BankingActionCard: View {
  let store: BankingActionStore
  let loadsState: Bool
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.stateStore) {
      BankingActionCardPhase(store: store, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { Task { await store.refresh() } }
    }
    .accessibilityElement(children: .contain)
  }
}

private struct BankingActionCardPhase: View {
  let store: BankingActionStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<BankingActionStore.Presentation>

  init(store: BankingActionStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, let current = presentation.data, current.isActive {
      BankingActionCardValue(store: store, presentation: current)
    } else {
      BankingActionCardContent(
        store: store, status: nil, loading: true,
        presentation: BankingActionStore.Presentation(), loadError: nil)
    }
  }
}

private struct BankingActionCardValue: View {
  let store: BankingActionStore
  let presentation: BankingActionStore.Presentation
  @LoadableValue private var value: Loadable<ChatBankingWorkspaceStatus>

  init(store: BankingActionStore, presentation: BankingActionStore.Presentation) {
    self.store = store
    self.presentation = presentation
    _value = LoadableValue(task: store.status, keepLast: true)
  }

  var body: some View {
    BankingActionCardContent(
      store: store, status: value.error == nil ? value.data : nil,
      loading: value.state == .loading, presentation: presentation,
      loadError: value.error.map(ChatRequestFailure.message(for:)))
  }
}

private struct BankingActionCardContent: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  let store: BankingActionStore
  let status: ChatBankingWorkspaceStatus?
  let loading: Bool
  let presentation: BankingActionStore.Presentation
  let loadError: String?
  @State private var showsDetails = false
  @State private var selectedAccountIDs: Set<String> = []
  @State private var initializedSelection = false
  @State private var duration: ChatBankingGrantDuration = .sevenDays

  private var error: String? { loadError ?? presentation.error }
  private var healthyAccounts: [ChatBankingWorkspaceStatus.Account] {
    status?.healthyAccounts ?? []
  }
  private var activeGrantMatches: Bool {
    guard let grant = status?.activeGrant else { return false }
    return grant.purpose == store.action.reason && !grant.accountIds.isEmpty
  }

  var body: some View {
    Button {
      if !initializedSelection, let active = status?.activeGrant {
        selectedAccountIDs = Set(active.accountIds)
        initializedSelection = true
      } else if !initializedSelection {
        selectedAccountIDs = Set(healthyAccounts.map(\.id))
        initializedSelection = true
      }
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: String(localized: "Banking access"), icon: "building-2",
        subtitle: store.action.reason, status: summaryStatus
      )
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityIdentifier("banking-action-card")
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(
        title: String(localized: "Banking access")
      ) {
        if let error {
          Section {
            OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
          }
        } else if activeGrantMatches {
          Section {
            OkouApprovalStatusRow(
              message: String(localized: "Banking access is active for this request."),
              icon: "circle-check", tone: .success)
          }
        } else if status?.session?.status == "pending" {
          Section {
            OkouApprovalStatusRow(
              message: String(localized: "Waiting for bank connection to finish…"),
              icon: "clock", tone: .muted)
          }
        }
        Section {
          Text(verbatim: store.action.reason).font(.okou(.body)).textSelection(.enabled)
        } header: {
          Text("Purpose").okouSectionHeader()
        }
        if let repairs = status?.connection?.repairInstitutions, !repairs.isEmpty {
          Section {
            ForEach(repairs) { institution in
              Button {
                Task {
                  await store.startConnect(
                    mode: "fix", institutionLoginId: institution.institutionLoginId)
                }
              } label: {
                HStack {
                  Text(verbatim: institution.institutionName ?? String(localized: "Bank account"))
                    .foregroundStyle(OkouColor.foreground)
                  Spacer()
                  Text("Repair").font(.okou(.subheadline)).foregroundStyle(OkouColor.destructive)
                }
              }
              .disabled(presentation.isWorking)
            }
          } header: {
            Text("Needs repair").okouSectionHeader()
          }
        }
        if !healthyAccounts.isEmpty {
          Section {
            ForEach(healthyAccounts) { account in
              let isSelected = selectedAccountIDs.contains(account.id)
              Button {
                if isSelected {
                  selectedAccountIDs.remove(account.id)
                } else {
                  selectedAccountIDs.insert(account.id)
                }
              } label: {
                HStack(spacing: OkouSpace.md) {
                  VStack(alignment: .leading, spacing: OkouSpace.two) {
                    Text(verbatim: account.name ?? account.institutionName ?? account.id)
                      .font(.okou(.body)).foregroundStyle(OkouColor.foreground)
                    let meta = [account.institutionName, account.last4.map { "••\($0)" }]
                      .compactMap { $0 }.joined(separator: " · ")
                    if !meta.isEmpty {
                      Text(verbatim: meta).font(.okou(.footnote))
                        .foregroundStyle(OkouColor.mutedForeground)
                    }
                  }
                  Spacer(minLength: OkouSpace.sm)
                  if isSelected {
                    OkouIcon("check", size: OkouIconSize.inline)
                      .foregroundStyle(OkouColor.foreground)
                  }
                }
                .contentShape(Rectangle())
              }
              .okouPlainButtonStyle()
            }
          } header: {
            Text("Accounts").okouSectionHeader()
          }
          Section {
            Picker("Allow for", selection: $duration) {
              Text("1 hour").tag(ChatBankingGrantDuration.oneHour)
              Text("24 hours").tag(ChatBankingGrantDuration.twentyFourHours)
              Text("\(7) days").tag(ChatBankingGrantDuration.sevenDays)
              Text("\(30) days").tag(ChatBankingGrantDuration.thirtyDays)
            }
            .okouValuePicker()
            .disabled(presentation.isWorking)
          } header: {
            Text("Duration").okouSectionHeader()
          }
        }
        Section {
          OkouApprovalLinkRow(title: "View on Web", destination: store.action.originalURL)
        }
      } footer: {
        footerActions
      }
      .sheet(
        isPresented: Binding(
          get: { presentation.connectURL != nil },
          set: { if !$0 { store.clearConnectURL() } })
      ) {
        if let connectURL = presentation.connectURL {
          ConnectorSafariView(url: connectURL) {
            store.clearConnectURL()
            Task { await store.refresh() }
          }
        }
      }
    }
  }

  private var summaryStatus: String {
    if presentation.isWorking { return String(localized: "Updating banking access…") }
    if loading { return String(localized: "Checking banking access…") }
    if error != nil { return String(localized: "Check banking status") }
    if status?.session?.status == "pending" { return String(localized: "Waiting for connection") }
    if activeGrantMatches, let count = status?.activeGrant?.accountIds.count {
      return String(localized: "\(count) accounts allowed")
    }
    return healthyAccounts.isEmpty
      ? String(localized: "Connect bank account") : String(localized: "Select accounts to allow")
  }

  @ViewBuilder private var footerActions: some View {
    if loading {
      OkouLoadingRow("Checking banking access…")
    } else if healthyAccounts.isEmpty {
      Button {
        Task { await store.startConnect(mode: "connect") }
      } label: {
        ChatSettingsActionLabel(title: "Connect bank account", isBusy: presentation.isWorking)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(presentation.isWorking)
      .accessibilityIdentifier("banking-connect")
    } else if activeGrantMatches {
      HStack(spacing: OkouSpace.sm) {
        Button("Revoke", role: .destructive) { Task { await store.revokeGrant() } }
          .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
          .disabled(presentation.isWorking)
        Button {
          requireAIDataSharing { Task { await store.continueChat() } }
        } label: {
          ChatSettingsActionLabel(title: "Continue chat", isBusy: presentation.isWorking)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
        .disabled(presentation.isWorking || presentation.continued)
      }
    } else {
      Text("The chat will continue after you allow access.")
        .okouSectionNote()
        .multilineTextAlignment(.center)
      Button {
        requireAIDataSharing {
          Task {
            await store.saveGrant(accountIDs: Array(selectedAccountIDs), duration: duration)
          }
        }
      } label: {
        ChatSettingsActionLabel(title: "Allow selected accounts", isBusy: presentation.isWorking)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(presentation.isWorking || selectedAccountIDs.isEmpty)
      .accessibilityIdentifier("banking-approve")
    }
  }
}

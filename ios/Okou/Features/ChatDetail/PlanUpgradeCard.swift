import CCState
import CCStateSwiftUI
import ChatData
import SwiftUI

/// Owns the workspace billing tier check for an upgrade-plan chat card.
@MainActor
final class PlanUpgradeStore {
  struct Presentation: Equatable {
    var isActive = false
  }

  let action: ChatPlanUpgradeAction
  let stateStore: CCState.Store
  let presentation: Computed<Presentation>
  private let active = CCState.State(false)
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let client: APIClient
  private let didFail: @MainActor (Error) -> Void
  private var readTask: Task<ChatBillingRecovery, Error>?
  private var closed = false

  var isActive: Bool { value(of: active) }

  init(
    action: ChatPlanUpgradeAction, client: APIClient, graph: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.action = action
    self.client = client
    stateStore = graph
    self.didFail = didFail
    let revision = revision
    reload = Command { context in try context.set(revision, update: { $0 + 1 }) }
    let active = active
    presentation = Computed { get in Presentation(isActive: try get(active)) }
  }

  lazy var status = makeStatus()

  private func makeStatus() -> Computed<Task<ChatBillingRecovery, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let task = Task<ChatBillingRecovery, Error> { @MainActor [weak self] in
        do {
          try Task.checkCancellation()
          let value = try await client.billingStatus()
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

  func refresh() {
    guard !closed else { return }
    readTask?.cancel()
    do { try stateStore.set(reload) } catch { didFail(error) }
  }

  func deactivate() {
    write(active, false)
    readTask?.cancel()
    readTask = nil
  }

  func close() {
    closed = true
    deactivate()
    do { try stateStore.set(lifetime, false) } catch { didFail(error) }
  }

  private func value<Value>(of signal: Signal<Value>) -> Value {
    do { return try stateStore.get(signal) } catch {
      preconditionFailure("Cannot read plan upgrade graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update plan upgrade graph: \(error)")
    }
  }

  isolated deinit { readTask?.cancel() }
}

struct PlanUpgradeCard: View {
  let store: PlanUpgradeStore
  let loadsState: Bool

  var body: some View {
    StoreProvider(store.stateStore) {
      PlanUpgradeCardPhase(store: store, loadsState: loadsState)
    }
    .accessibilityElement(children: .contain)
  }
}

private struct PlanUpgradeCardPhase: View {
  let store: PlanUpgradeStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<PlanUpgradeStore.Presentation>

  init(store: PlanUpgradeStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, presentation.data?.isActive == true {
      PlanUpgradeCardValue(store: store)
    } else {
      PlanUpgradeCardContent(
        action: store.action, billing: nil, loading: true, error: nil, refresh: {})
    }
  }
}

private struct PlanUpgradeCardValue: View {
  let store: PlanUpgradeStore
  @LoadableValue private var value: Loadable<ChatBillingRecovery>

  init(store: PlanUpgradeStore) {
    self.store = store
    _value = LoadableValue(task: store.status, keepLast: true)
  }

  var body: some View {
    PlanUpgradeCardContent(
      action: store.action, billing: value.data, loading: value.state == .loading,
      error: value.error.map(ChatRequestFailure.message(for:)),
      refresh: store.refresh)
  }
}

private struct PlanUpgradeCardContent: View {
  let action: ChatPlanUpgradeAction
  let billing: ChatBillingRecovery?
  let loading: Bool
  let error: String?
  let refresh: () -> Void
  @State private var showsDetails = false
  @State private var opensWeb = false

  private var available: Bool { billing?.canUpgradePlan ?? false }

  var body: some View {
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: available || loading
          ? String(localized: "Upgrade workspace")
          : String(localized: "Action unavailable"),
        icon: "coins",
        subtitle: available || loading ? String(localized: "Compare plans") : nil,
        status: summaryStatus
      )
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityIdentifier("plan-upgrade-card")
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(
        title: String(localized: "Workspace plan")
      ) {
        if let error {
          Section {
            OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
          }
        } else if let billing, !billing.canUpgradePlan {
          Section {
            OkouApprovalStatusRow(
              message: String(localized: "Plan upgrades are unavailable for this workspace."),
              icon: "info", tone: .muted)
          }
        }
        if let billing {
          Section {
            if let tier = billing.tier {
              OkouApprovalDetailRow(title: "Current plan", value: tier.capitalized)
            }
            OkouApprovalDetailRow(
              title: "Credits",
              value: billing.creditBalance.formatted(.number.precision(.fractionLength(0...2))))
          } footer: {
            Text("Review workspace plans and billing options on Okou Web.").okouSectionNote()
          }
        }
      } footer: {
        if loading {
          OkouLoadingRow("Checking workspace plan…")
        } else if available {
          Button("Compare plans on Web") { opensWeb = true }
            .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
            .accessibilityIdentifier("plan-upgrade-open")
        } else if error != nil {
          Button("Retry", action: refresh)
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        } else {
          Button("Done") { showsDetails = false }
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        }
      }
      .sheet(isPresented: $opensWeb) {
        ConnectorSafariView(url: action.originalURL) {
          opensWeb = false
          refresh()
        }
      }
    }
  }

  private var summaryStatus: String {
    if loading { return String(localized: "Checking plan…") }
    if error != nil { return String(localized: "Open to check plan") }
    return available
      ? String(localized: "Review upgrade options")
      : String(localized: "Unavailable for this workspace")
  }
}

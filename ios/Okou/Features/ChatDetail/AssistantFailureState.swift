import ChatData
import ChatDomain
import Foundation

/// All changing card inputs participate in the native collection's measurement revision.
struct AssistantFailureState: Equatable {
  let failure: ChatFailure
  let recovery: ChatFailure.Recovery
  let isCurrent: Bool
  let isBusy: Bool
  let canSend: Bool
  let accountLabel: String?
  let disconnected: Bool
  let resetDetails: [String]
  let resetAccountID: String?
  let resetsRemaining: Int
  let accountError: String?
  var billing: ChatBillingRecovery?
  var billingError: String?

  var showsModelPicker: Bool {
    recovery.showsModelPicker
      || (recovery.kind == .retryable
        && ![
          "guest_root_filesystem_full", "guest_home_filesystem_full",
          "guest_memory_oom_killed", "sandbox_dns_readiness_failed",
          "codex_access_program_unavailable"
        ]
        .contains(failure.reason))
  }
  var actionTitle: String { recovery.continues ? "Continue" : "Try again" }

  /// `models` is the selection's graph value for this render; nil reads its current value.
  /// Views pass the model selection and connector state they resolved for this render.
  @MainActor static func make(
    failure: ChatFailure, current: Bool, selection: ChatModelSelectionStore?,
    models: ChatModelSelectionStore.Presentation? = nil,
    connectors: ComposerConnectorStore.Status? = nil, subscriptionsBusy: Bool? = nil,
    accounts: [PersonalSubscription]?, busy: Bool, accountsError: String? = nil
  ) -> Self {
    let models = models ?? selection?.presentation
    let chosen = models?.selection ?? ChatModelSelection()
    let route = models?.configuration?.row(for: chosen)?.subscriptionType
    let framework: ChatFailure.Framework? =
      switch route {
      case .codex: .codex
      case .claude: .claude
      case .antigravity where failure.reason == KnownRunFailureReason.usageLimit.rawValue:
        .antigravity
      case .grok where failure.reason == KnownRunFailureReason.usageLimit.rawValue: .grok
      default: nil
      }
    let recovery = failure.recovery(personalFramework: current ? framework : nil)
    let subscriptions = selection?.models.subscriptions
    let readsAccount =
      current && recovery.kind == .usage && framework != nil
      && framework == recovery.framework
    // Run failures carry no account ID. This is the account for an explicit retry.
    let active =
      readsAccount
      ? accounts?.first {
        $0.type == route?.rawValue && $0.isActive != false
      }
      : nil
    let account = active?.needsReconnect == false ? active : nil
    let usage = account?.subscriptionUsage
    let windows: [(String, PersonalSubscription.Window?)]
    switch recovery.window {
    case .fiveHour: windows = [("5h", usage?.fiveHour)]
    case .weekly: windows = [("Week", usage?.weekly)]
    case .unknown:
      windows = [("5h", usage?.fiveHour), ("Week", usage?.weekly), ("Month", usage?.monthly)]
        .filter { $0.1?.remaining == 0 }
    default: windows = []
    }
    let details = windows.compactMap { label, window -> String? in
      guard let date = window?.resetAt, date > .now else { return nil }
      let time = date.formatted(date: .abbreviated, time: .shortened)
      return windows.count > 1 ? "\(label) resets \(time)" : "Resets \(time)"
    }
    let resets = account?.subscriptionResetCredits ?? 0
    let resetAllowed = recovery.framework == .codex && !recovery.modelScoped && resets > 0
    return Self(
      failure: failure, recovery: recovery, isCurrent: current,
      isBusy: busy || models?.isMutating == true
        || (subscriptionsBusy ?? (subscriptions?.isMutating == true))
        || (readsAccount && accounts == nil && accountsError == nil),
      canSend: selection.map {
        (connectors ?? $0.connectors.status).canSend && models?.allowsSending == true
      } ?? true,
      accountLabel: active?.accountEmail ?? active?.accountLabel ?? active?.workspaceName,
      disconnected: readsAccount && accounts != nil && active == nil,
      resetDetails: details.isEmpty ? recovery.resetLabel.map { ["Resets \($0)"] } ?? [] : details,
      resetAccountID: resetAllowed ? account?.id : nil, resetsRemaining: resets,
      accountError: readsAccount && accounts == nil ? accountsError : nil)
  }
}

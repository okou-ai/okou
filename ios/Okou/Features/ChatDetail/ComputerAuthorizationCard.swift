import CCStateSwiftUI
import ChatData
import SwiftUI

struct ComputerAuthorizationCard: View {
  let store: ComputerAuthorizationStore
  let loadsState: Bool
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.stateStore) {
      ComputerAuthorizationCardPhase(store: store, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { Task { await store.refresh() } }
    }
    .accessibilityIdentifier("computer-authorization-\(store.action.kind.rawValue)")
  }
}

private struct ComputerAuthorizationCardPhase: View {
  let store: ComputerAuthorizationStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<ComputerAuthorizationStore.Presentation>

  init(store: ComputerAuthorizationStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, let current = presentation.data, current.isActive {
      ComputerAuthorizationCardValue(store: store, attempt: current.attempt)
    } else {
      ComputerAuthorizationCardContent(
        kind: store.action.kind, request: nil, loading: true, error: nil,
        isWorking: false, needsContinuation: false, hasContinued: false,
        selectedHostID: .constant(nil), decide: { _ in }, retry: {})
    }
  }
}

private struct ComputerAuthorizationCardValue: View {
  let store: ComputerAuthorizationStore
  let attempt: ComputerAuthorizationStore.Attempt
  @LoadableValue private var value: Loadable<ChatComputerAuthorizationRequest>

  init(store: ComputerAuthorizationStore, attempt: ComputerAuthorizationStore.Attempt) {
    self.store = store
    self.attempt = attempt
    _value = LoadableValue(task: store.request, keepLast: true)
  }

  var body: some View {
    ComputerAuthorizationCardContent(
      kind: store.action.kind, request: value.data, loading: value.state == .loading,
      error: attempt.error ?? value.error.map(ChatRequestFailure.message(for:)),
      isWorking: attempt.isWorking, needsContinuation: attempt.needsContinuation,
      hasContinued: attempt.hasContinued,
      selectedHostID: Binding(
        get: {
          value.data.flatMap {
            ComputerAuthorizationStore.selectedHost(in: $0, chosen: attempt.chosenHostID)
          }
        },
        set: { store.selectHost($0) }),
      decide: { decision in Task { await store.decide(decision) } },
      retry: { Task { await store.refresh() } })
  }
}

/// The same native presentation is used by the transcript and the Debug catalog.
struct ComputerAuthorizationCardContent: View {
  let kind: ChatComputerAuthorizationAction.Kind
  let request: ChatComputerAuthorizationRequest?
  let loading: Bool
  let error: String?
  let isWorking: Bool
  let needsContinuation: Bool
  let hasContinued: Bool
  @Binding var selectedHostID: String?
  let decide: (ComputerAuthorizationStore.Decision) -> Void
  let retry: () -> Void
  @State private var showsDetails = false

  var body: some View {
    TimelineView(.explicit(request.map { [$0.expiresAt] } ?? [])) { _ in
      let status = request?.effectiveStatus(at: .now)
      Button {
        showsDetails = true
      } label: {
        ChatCardSummary(
          title: title, icon: icon, subtitle: request?.computerName,
          status: summaryStatus(status)
        )
      }
      .buttonStyle(.plain)
      .sheet(isPresented: $showsDetails) {
        OkouApprovalSheet(title: title) {
          if let error {
            Section {
              OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
            }
          } else if status == .approved {
            Section {
              OkouApprovalStatusRow(
                message: description(status), icon: "circle-check", tone: .success)
            }
          }
          Section {
            if let name = request?.computerName {
              OkouApprovalDetailRow(title: "Computer", value: name)
            }
            if kind == .computerUse {
              Picker("Computer", selection: $selectedHostID) {
                Text("Select computer").tag(nil as String?)
                ForEach(request?.hosts.filter { $0.status == "online" } ?? []) { host in
                  Text(verbatim: host.displayName).tag(Optional(host.id))
                }
              }
              .okouValuePicker()
              .disabled(isWorking || status != .pending)
              .accessibilityIdentifier("authorization-computer")
            }
            if status != .approved {
              Text(verbatim: description(status))
                .font(.okou(.body))
                .textSelection(.enabled)
            }
          } header: {
            Text("Details").okouSectionHeader()
          }
        } footer: {
          controls(status)
        }
      }
      .sensoryFeedback(.success, trigger: hasContinued)
    }
  }

  private var title: String {
    switch kind {
    case .computerUse: String(localized: "Computer Use")
    case .browser: String(localized: "Cloud Browser")
    case .shell: String(localized: "Shell access")
    }
  }

  private var icon: String {
    switch kind {
    case .computerUse: "monitor"
    case .browser: "globe"
    case .shell: "terminal"
    }
  }

  private var approvalLabel: String {
    kind == .shell ? String(localized: "Allow for 1 hour") : String(localized: "Authorize")
  }

  private func summaryStatus(_ status: ChatShellAuthorization.Status?) -> String {
    if error != nil { return String(localized: "Check request status") }
    if isWorking { return String(localized: "Updating access…") }
    if status == .pending { return String(localized: "Waiting for your confirmation") }
    return description(status)
  }

  private func description(_ status: ChatShellAuthorization.Status?) -> String {
    if loading { return String(localized: "Loading request…") }
    guard let status else { return String(localized: "Authorization unavailable") }
    switch status {
    case .approved:
      if hasContinued { return String(localized: "Authorized · Chat continued") }
      if needsContinuation { return String(localized: "Authorized · Tap again to continue chat") }
      return kind == .shell
        ? String(localized: "Allowed for 1 hour") : String(localized: "Authorized for this chat")
    case .denied: return String(localized: "Denied")
    case .revoked: return String(localized: "Access revoked")
    case .expired: return String(localized: "Request expired")
    case .pending:
      switch request?.approvalBlockedReason {
      case "run_active": return String(localized: "Wait for the current run to finish, then allow.")
      case "chat_busy": return String(localized: "This chat is busy. Try again in a moment.")
      case "computer_changed": return String(localized: "The chat now uses a different computer.")
      case "run_unavailable": return String(localized: "The run that asked is no longer available.")
      default: break
      }
      if kind == .computerUse {
        return request?.hosts.contains { $0.status == "online" } == true
          ? String(localized: "Choose a computer to use for this chat.")
          : String(localized: "Open Okou on your computer to bring it online.")
      }
      if kind == .browser { return String(localized: "Enable Cloud Browser for this chat.") }
      let name = request?.computerName ?? ""
      return request?.reason ?? String(localized: "Run commands on \(name)?")
    }
  }

  @ViewBuilder private func controls(_ status: ChatShellAuthorization.Status?) -> some View {
    if loading {
      OkouLoadingRow("Loading request…")
    } else if status == .pending || (status == .approved && needsContinuation) {
      let primaryTitle =
        status == .approved ? String(localized: "Continue task") : approvalLabel
      let isDisabled =
        loading || isWorking || request?.approvalBlockedReason != nil
        || (kind == .computerUse && status == .pending && selectedHostID == nil)
      if kind == .shell && status == .pending {
        HStack(spacing: OkouSpace.sm) {
          Button("Deny", role: .destructive) { decide(.deny) }
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
            .disabled(isWorking)
          Button {
            decide(.approve)
          } label: {
            ChatSettingsActionLabel(title: LocalizedStringKey(primaryTitle), isBusy: isWorking)
          }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
          .disabled(isDisabled)
          .accessibilityIdentifier("authorization-approve")
        }
      } else {
        Button {
          decide(.approve)
        } label: {
          ChatSettingsActionLabel(title: LocalizedStringKey(primaryTitle), isBusy: isWorking)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
        .disabled(isDisabled)
        .accessibilityIdentifier("authorization-approve")
      }
    } else if status == .approved {
      if kind == .shell {
        Button("Revoke access", role: .destructive) { decide(.revoke) }
          .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
          .disabled(isWorking)
      } else {
        Button("Done") { showsDetails = false }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      }
    } else {
      Button("Refresh", action: retry)
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(isWorking)
    }
  }
}

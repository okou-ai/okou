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
    .accessibilityIdentifier("computer-authorization-browser")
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
        request: nil, loading: true, error: nil,
        isWorking: false, needsContinuation: false, hasContinued: false,
        onApprove: {}, retry: {})
    }
  }
}

private struct ComputerAuthorizationCardValue: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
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
      request: value.data, loading: value.state == .loading,
      error: attempt.error ?? value.error.map(ChatRequestFailure.message(for:)),
      isWorking: attempt.isWorking, needsContinuation: attempt.needsContinuation,
      hasContinued: attempt.hasContinued,
      onApprove: { requireAIDataSharing { Task { await store.approve() } } },
      retry: { Task { await store.refresh() } })
  }
}

/// The same native presentation is used by the transcript and the Debug catalog.
struct ComputerAuthorizationCardContent: View {
  let request: ChatComputerAuthorizationRequest?
  let loading: Bool
  let error: String?
  let isWorking: Bool
  let needsContinuation: Bool
  let hasContinued: Bool
  let onApprove: () -> Void
  let retry: () -> Void
  @State private var showsDetails = false

  var body: some View {
    TimelineView(.explicit(request.map { [$0.expiresAt] } ?? [])) { _ in
      let status = request?.effectiveStatus(at: .now)
      Button {
        showsDetails = true
      } label: {
        ChatCardSummary(
          title: title, icon: "globe", subtitle: nil,
          status: summaryStatus(status)
        )
      }
      .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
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
          if status != .approved {
            Section {
              Text(verbatim: description(status))
                .font(.okou(.body))
                .textSelection(.enabled)
            } header: {
              Text("Details").okouSectionHeader()
            }
          }
        } footer: {
          controls(status)
        }
      }
      .sensoryFeedback(.success, trigger: hasContinued)
    }
  }

  private var title: String { String(localized: "Cloud Browser") }

  private func summaryStatus(_ status: ChatComputerAuthorizationRequest.Status?) -> String {
    if error != nil { return String(localized: "Check request status") }
    if isWorking { return String(localized: "Updating access…") }
    if status == .pending { return String(localized: "Waiting for your confirmation") }
    return description(status)
  }

  private func description(_ status: ChatComputerAuthorizationRequest.Status?) -> String {
    if loading { return String(localized: "Loading request…") }
    guard let status else { return String(localized: "Authorization unavailable") }
    switch status {
    case .approved:
      if hasContinued { return String(localized: "Authorized · Chat continued") }
      if needsContinuation { return String(localized: "Authorized · Tap again to continue chat") }
      return String(localized: "Authorized for this chat")
    case .expired: return String(localized: "Request expired")
    case .pending: return String(localized: "Enable Cloud Browser for this chat.")
    }
  }

  @ViewBuilder private func controls(_ status: ChatComputerAuthorizationRequest.Status?)
    -> some View
  {
    if loading {
      OkouLoadingRow("Loading request…")
    } else if status == .pending || (status == .approved && needsContinuation) {
      Button(action: onApprove) {
        ChatSettingsActionLabel(
          title: status == .approved ? "Continue task" : "Authorize", isBusy: isWorking)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(isWorking)
      .accessibilityIdentifier("authorization-approve")
    } else if status == .approved {
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
    } else {
      Button("Refresh", action: retry)
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(isWorking)
    }
  }
}

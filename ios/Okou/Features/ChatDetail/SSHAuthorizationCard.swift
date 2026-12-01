import CCStateSwiftUI
import ChatData
import SwiftUI

struct SSHAuthorizationCard: View {
  let store: SSHAuthorizationStore
  let loadsState: Bool
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.stateStore) {
      SSHAuthorizationCardPhase(store: store, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { Task { await store.refresh() } }
    }
    .accessibilityElement(children: .contain)
  }
}

private struct SSHAuthorizationCardPhase: View {
  let store: SSHAuthorizationStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<SSHAuthorizationStore.Presentation>

  init(store: SSHAuthorizationStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, let current = presentation.data, current.isActive {
      SSHAuthorizationCardValue(store: store, presentation: current)
    } else {
      SSHAuthorizationCardContent(
        action: store.action, request: nil, loading: true, working: false, error: nil,
        decide: { _ in }, refresh: {})
    }
  }
}

private struct SSHAuthorizationCardValue: View {
  let store: SSHAuthorizationStore
  let presentation: SSHAuthorizationStore.Presentation
  @LoadableValue private var value: Loadable<ChatSSHAuthorization>

  init(store: SSHAuthorizationStore, presentation: SSHAuthorizationStore.Presentation) {
    self.store = store
    self.presentation = presentation
    _value = LoadableValue(task: store.request, keepLast: true)
  }

  var body: some View {
    SSHAuthorizationCardContent(
      action: store.action, request: value.error == nil ? value.data : nil,
      loading: value.state == .loading, working: presentation.isWorking,
      error: value.error.map(ChatRequestFailure.message(for:)) ?? presentation.error,
      decide: store.decide, refresh: store.refresh
    )
    .task(id: deadline) {
      guard let deadline else { return }
      do {
        try await Task.sleep(for: .seconds(max(0, deadline.timeIntervalSinceNow)))
        try Task.checkCancellation()
        await store.refresh()
      } catch is CancellationError {
      } catch {
        // Refresh retains failures in the original request, with an explicit retry.
      }
    }
  }

  private var deadline: Date? {
    value.data?.status == .pending ? value.data?.requestExpiresAt : nil
  }
}

/// Shared by the transcript and the on-demand native component catalog.
struct SSHAuthorizationCardContent: View {
  let action: ChatSSHAuthorizationAction
  let request: ChatSSHAuthorization?
  let loading: Bool
  let working: Bool
  let error: String?
  let decide: (SSHAuthorizationStore.Decision) async -> Void
  let refresh: () async -> Void
  @State private var showsDetails = false

  var body: some View {
    TimelineView(.explicit(request.map { [$0.requestExpiresAt] } ?? [])) { _ in
      let status = request?.effectiveStatus(at: .now)
      Button {
        showsDetails = true
      } label: {
        ChatCardSummary(
          title: title(status), icon: status == .approved ? "check" : "shield-check",
          subtitle: request?.displayName, status: summaryStatus(status)
        )
      }
      .buttonStyle(.plain)
      .accessibilityIdentifier("ssh-authorization-details")
      .sheet(isPresented: $showsDetails) {
        SSHAuthorizationDetails(
          action: action, request: request, status: status, error: error,
          message: message(status)
        ) {
          if status == .pending && error == nil && request?.approvalBlockedReason == nil {
            Text("The task continues automatically after you allow access.")
              .okouSectionNote()
              .multilineTextAlignment(.center)
          }
          controls(status)
        }
      }
    }
  }

  private func summaryStatus(_ status: ChatSSHAuthorization.Status?) -> String? {
    if working { return String(localized: "Updating access…") }
    if loading { return String(localized: "Loading request…") }
    if error != nil { return String(localized: "Check request status") }
    if request == nil { return String(localized: "SSH request unavailable") }
    if status == .pending { return String(localized: "Review access") }
    if status == .approved && request?.continuationPending == true {
      return String(localized: "Continue task")
    }
    return nil
  }

  private func title(_ status: ChatSSHAuthorization.Status?) -> String {
    switch status {
    case .approved: String(localized: "SSH access allowed")
    case .revoked: String(localized: "SSH access revoked")
    case .denied: String(localized: "SSH access denied")
    case .expired: String(localized: "SSH request expired")
    case .stale: String(localized: "SSH request changed")
    case .pending, nil: String(localized: "SSH access")
    }
  }

  private func message(_ status: ChatSSHAuthorization.Status?) -> String? {
    if error != nil {
      return String(localized: "Unable to confirm the result. Check the request status.")
    }
    switch status {
    case .expired, .stale: return String(localized: "Ask for a new request in this chat.")
    default: return nil
    }
  }

  @ViewBuilder private func controls(_ status: ChatSSHAuthorization.Status?) -> some View {
    if let request {
      if status == .pending || (status == .approved && request.continuationPending) {
        Button {
          Task { await decide(.approve) }
        } label: {
          HStack(spacing: OkouSpace.sm) {
            if working { ProgressView().controlSize(.small).tint(OkouColor.primaryForeground) }
            if status == .approved {
              Text("Continue task")
            } else {
              Text("Allow in this chat")
            }
          }
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
        .disabled(loading || working || request.approvalBlockedReason != nil)
        .accessibilityIdentifier("ssh-authorization-approve")
      }
      if status == .approved {
        Button("Revoke access", role: .destructive) { Task { await decide(.revoke) } }
          .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
          .disabled(loading || working)
          .accessibilityIdentifier("ssh-authorization-revoke")
      }
    }
    if !loading && (request == nil || error != nil) {
      Button("Check status") { Task { await refresh() } }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(working)
        .accessibilityIdentifier("ssh-authorization-refresh")
    } else if loading {
      OkouLoadingRow("Loading request…")
    }
  }
}

private struct SSHAuthorizationDetails<Actions: View>: View {
  let action: ChatSSHAuthorizationAction
  let request: ChatSSHAuthorization?
  let status: ChatSSHAuthorization.Status?
  let error: String?
  let message: String?
  @ViewBuilder let actions: () -> Actions

  var body: some View {
    OkouApprovalSheet(title: String(localized: "Access details")) {
      if status == .approved {
        Section {
          OkouApprovalStatusRow(
            message: String(localized: "SSH access allowed in this chat"),
            icon: "circle-check", tone: .success)
        }
      } else if let blocker = request?.approvalBlockedReason {
        Section {
          OkouApprovalStatusRow(
            message: sshApprovalBlocker(blocker), icon: "circle-alert", tone: .destructive)
        }
      } else if let message {
        Section {
          OkouApprovalStatusRow(
            message: message, icon: "circle-alert",
            tone: error == nil ? .muted : .destructive)
        }
      }
      if let error {
        Section {
          OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
        }
      }
      if let request {
        Section {
          OkouApprovalDetailRow(title: "Host", value: request.displayName)
          OkouApprovalDetailRow(title: "Address", value: request.target, monospaced: true)
          OkouApprovalDetailRow(
            title: "Access scope", value: String(localized: "This host · This chat only"))
        }
        Section {
          Text(verbatim: request.reason)
            .font(.okou(.body))
            .textSelection(.enabled)
        } header: {
          Text("Purpose").okouSectionHeader()
        } footer: {
          Text(
            "Allow commands and file transfers as this remote user until access is turned off."
          )
          .okouSectionNote()
        }
        if !request.requiredPermissions.isEmpty {
          Section {
            ForEach(request.requiredPermissions) { item in
              OkouApprovalDetailRow(
                title: LocalizedStringKey(item.connectorSlug), value: item.permission,
                monospaced: true)
            }
          } header: {
            Text("Required connector permissions").okouSectionHeader()
          } footer: {
            Text("Approve these separately using the permission cards in this chat.")
              .okouSectionNote()
          }
        }
      }
      Section {
        OkouApprovalLinkRow(title: "View on Web", destination: action.originalURL)
      }
    } footer: {
      actions()
    }
  }
}

private func sshApprovalBlocker(_ reason: String) -> String {
  switch reason {
  case "run_active", "chat_busy":
    String(localized: "Wait for the current task to finish before allowing access.")
  case "permissions_required":
    String(localized: "Approve the required connector permissions first.")
  case "host_changed": String(localized: "The host configuration changed. Ask for a new request.")
  case "run_unavailable":
    String(localized: "The requesting run is unavailable. Ask for a new request.")
  default: String(localized: "This request cannot be approved right now.")
  }
}

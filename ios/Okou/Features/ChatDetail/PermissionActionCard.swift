import CCStateSwiftUI
import ChatData
import SwiftUI

struct PermissionActionCard: View {
  let store: PermissionActionStore
  let loadsState: Bool
  private let read: PermissionCardRead<ChatPermissionSnapshot>

  init(store: PermissionActionStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    read = store.read
  }

  var body: some View {
    PermissionCardReadView(read: read) { phase in
      PermissionActionCardContent(store: store, phase: phase, loadsState: loadsState)
    }
  }
}

private struct PermissionActionCardContent: View {
  let store: PermissionActionStore
  let phase: Loadable<ChatPermissionSnapshot>
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<PermissionActionStore.Presentation>
  @State private var showsDetails = false

  init(store: PermissionActionStore, phase: Loadable<ChatPermissionSnapshot>, loadsState: Bool) {
    self.store = store
    self.phase = phase
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  private var current: PermissionActionStore.Presentation {
    presentation.data ?? PermissionActionStore.Presentation(duration: store.action.duration)
  }
  private var isLoading: Bool { phase.state == .loading }
  private var snapshot: ChatPermissionSnapshot? {
    current.displayedSnapshot(phase.data, loading: isLoading)
  }
  private var review: PermissionActionReview {
    PermissionActionReview(action: store.action, snapshot: snapshot)
  }
  private var needsContinuation: Bool { current.needsContinuation && review.applied }
  private var error: String? {
    phase.error.map(ChatRequestFailure.message(for:)) ?? current.error
  }

  private var permission: String {
    store.action.permission == "__unknown__"
      ? String(localized: "Other endpoints") : store.action.permission
  }
  private var status: String {
    if current.isSaving {
      return current.isContinuing
        ? String(localized: "Continuing chat…") : String(localized: "Saving permission…")
    }
    if isLoading || (snapshot == nil && error == nil) {
      return String(localized: "Checking permission…")
    }
    if error != nil { return String(localized: "Open details to check permission") }
    if snapshot != nil && !review.hasPermission {
      return String(localized: "Permission unavailable")
    }
    if needsContinuation {
      return String(localized: "Permission saved · Continuation needed")
    }
    if review.applied {
      if let expiry = review.grant?.expiresAt, expiry > .now {
        let date = expiry.formatted(.dateTime.month(.abbreviated).day().hour().minute())
        return String(localized: "Expires \(date)")
      }
      return store.action.action == .allow
        ? String(localized: "Allowed · No expiration") : String(localized: "Denied")
    }
    if review.grant?.expiresAt.map({ $0 <= .now }) == true {
      return String(localized: "Previous permission expired")
    }
    return String(localized: "Waiting for your confirmation")
  }

  var body: some View {
    let connectorLabel = review.metadata?.label ?? store.action.connectorSlug
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: String(localized: "\(connectorLabel) permissions"), icon: "shield-check",
        subtitle: store.action.action == .allow
          ? String(localized: "Allow \(permission)") : String(localized: "Deny \(permission)"),
        status: status
      )
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityIdentifier("permission-review")
    .accessibilityElement(children: .contain)
    .accessibilityIdentifier("permission-action-card")
    .sheet(isPresented: $showsDetails) {
      PermissionActionDetails(store: store)
    }
    // Each activation is a new load request, including one whose inactive state never rendered.
    .task(id: loadsState && current.isActive ? current.activation : 0) {
      if loadsState { await store.loadIfNeeded() }
    }
  }
}

struct PermissionActionDetails: View {
  let store: PermissionActionStore
  private let read: PermissionCardRead<ChatPermissionSnapshot>

  init(store: PermissionActionStore) {
    self.store = store
    read = store.read
  }

  var body: some View {
    PermissionCardReadView(read: read) { phase in
      PermissionActionDetailsContent(store: store, phase: phase)
    }
  }
}

private struct PermissionActionDetailsContent: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  let store: PermissionActionStore
  let phase: Loadable<ChatPermissionSnapshot>
  @LoadableValue private var presentation: Loadable<PermissionActionStore.Presentation>
  @Environment(\.dismiss) private var dismiss
  @Environment(\.permissionWorkspaceName) private var workspaceName

  init(store: PermissionActionStore, phase: Loadable<ChatPermissionSnapshot>) {
    self.store = store
    self.phase = phase
    _presentation = LoadableValue(store.presentation)
  }

  private var current: PermissionActionStore.Presentation {
    presentation.data ?? PermissionActionStore.Presentation(duration: store.action.duration)
  }
  private var isLoading: Bool { phase.state == .loading }
  private var snapshot: ChatPermissionSnapshot? {
    current.displayedSnapshot(phase.data, loading: isLoading)
  }
  private var review: PermissionActionReview {
    PermissionActionReview(action: store.action, snapshot: snapshot)
  }
  private var needsContinuation: Bool { current.needsContinuation && review.applied }
  private var error: String? {
    phase.error.map(ChatRequestFailure.message(for:)) ?? current.error
  }

  var body: some View {
    OkouApprovalSheet(title: String(localized: "Permission request")) {
      if snapshot == nil && error == nil {
        Section {
          OkouLoadingRow("Checking permission…")
        }
      } else {
        if let error = error {
          Section {
            if snapshot == nil && !isLoading {
              OkouLoadErrorRow(message: error, actionTitle: "Retry loading") {
                await store.refresh()
              }
            } else {
              OkouLoadErrorRow(message: error)
            }
          }
        }
        if snapshot != nil && !review.hasPermission && !isLoading {
          Section {
            OkouApprovalStatusRow(
              message: String(localized: "This permission is no longer available."),
              icon: "circle-alert", tone: .muted)
          }
        }
        if review.applied && !current.isSaving {
          Section {
            OkouApprovalStatusRow(
              message: appliedSummary, icon: "circle-check", tone: .success)
          }
        }
        requestSummarySections
        if review.hasPermission && (!review.applied || needsContinuation || current.isSaving),
          store.action.action == .allow
            && (current.isSaving ? !current.isContinuing : !needsContinuation)
        {
          Section {
            PermissionDurationPicker(
              selection: Binding(get: { current.duration }, set: { store.duration = $0 })
            )
            .disabled(current.isSaving || isLoading)
            .accessibilityIdentifier("permission-duration")
          } header: {
            Text("Duration").okouSectionHeader()
          }
        }
      }
    } footer: {
      confirmationFooter
    }
  }

  private var appliedSummary: String {
    let verb =
      store.action.action == .allow
      ? String(localized: "Allowed") : String(localized: "Denied")
    if let expiry = review.grant?.expiresAt, expiry > .now {
      let formatted = expiry.formatted(date: .abbreviated, time: .shortened)
      return String(localized: "\(verb) · Expires \(formatted)")
    }
    if store.action.action == .allow {
      return String(localized: "\(verb) · No expiration")
    }
    return verb
  }

  @ViewBuilder private var requestSummarySections: some View {
    let permissionLabel =
      store.action.permission == "__unknown__"
      ? String(localized: "Other endpoints") : store.action.permission
    Section {
      OkouApprovalDetailRow(
        title: "Service", value: review.metadata?.label ?? store.action.connectorSlug)
      OkouApprovalDetailRow(
        title: "Workspace", value: workspaceName ?? store.action.member.workspaceID)
      OkouApprovalDetailRow(title: "Permission", value: permissionLabel, monospaced: true)
      if let method = store.action.method, let path = store.action.path {
        OkouApprovalDetailRow(title: "Endpoint", value: "\(method) \(path)", monospaced: true)
      }
    } footer: {
      Text("These permissions apply to this connector across your chats and accounts.")
        .okouSectionNote()
    }
    let description = review.metadata?.permissions.first(where: {
      $0.name == store.action.permission
    })?.description
    if description != nil || (store.action.reason?.isEmpty == false) {
      Section {
        if let description {
          Text(verbatim: description).font(.okou(.body)).textSelection(.enabled)
        }
        if let reason = store.action.reason, !reason.isEmpty {
          Text(verbatim: reason).font(.okou(.subheadline)).foregroundStyle(
            OkouColor.mutedForeground
          ).textSelection(.enabled)
        }
      } header: {
        Text("Details").okouSectionHeader()
      }
    }
  }

  @ViewBuilder private var confirmationFooter: some View {
    if snapshot == nil && error == nil {
      OkouLoadingRow("Checking permission…")
    } else if review.hasPermission && (!review.applied || needsContinuation || current.isSaving) {
      if store.action.callbackPrompt != nil {
        Text("The chat will continue after confirmation.")
          .okouSectionNote()
          .multilineTextAlignment(.center)
      }
      let reviewed = snapshot
      let continueOnly = needsContinuation
      Button {
        requireAIDataSharing {
          Task { await store.confirm(reviewing: reviewed, continueOnly: continueOnly) }
        }
      } label: {
        ChatSettingsActionLabel(title: confirmationTitle, isBusy: current.isSaving)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(
        !current.canConfirm(store.action, reviewing: snapshot) || isLoading || phase.error != nil
      )
      .accessibilityIdentifier("permission-confirm")
    } else {
      Button("Done") { dismiss() }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    }
  }

  private var confirmationTitle: LocalizedStringKey {
    if current.isSaving {
      return current.isContinuing ? "Continuing chat…" : "Saving permission…"
    }
    if needsContinuation { return "Continue chat" }
    return store.action.action == .allow ? "Allow permission" : "Deny permission"
  }
}

struct PermissionDurationPicker: View {
  @Binding var selection: ChatPermissionAction.Duration

  var body: some View {
    Picker("Allow for", selection: $selection) {
      Text("1 hour").tag(ChatPermissionAction.Duration.hour)
      Text("24 hours").tag(ChatPermissionAction.Duration.day)
      Text("\(7) days").tag(ChatPermissionAction.Duration.week)
      Text("Always").tag(ChatPermissionAction.Duration.always)
    }
    .okouValuePicker()
  }
}

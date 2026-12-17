import CCStateSwiftUI
import ChatData
import SwiftUI

struct PermissionBatchCard: View {
  let store: PermissionBatchStore
  let loadsState: Bool
  private let read: PermissionCardRead<ChatPermissionBatchSnapshot>

  init(store: PermissionBatchStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    read = store.read
  }
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    PermissionCardReadView(read: read) { phase in
      PermissionBatchCardContent(store: store, phase: phase, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && store.isActive && loadsState {
        Task { await store.refresh() }
      }
    }
  }
}

private struct PermissionBatchCardContent: View {
  let store: PermissionBatchStore
  let phase: Loadable<ChatPermissionBatchSnapshot>
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<PermissionBatchStore.Presentation>
  @State private var showsDetails = false

  init(
    store: PermissionBatchStore, phase: Loadable<ChatPermissionBatchSnapshot>, loadsState: Bool
  ) {
    self.store = store
    self.phase = phase
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  private var current: PermissionBatchStore.Presentation {
    presentation.data ?? PermissionBatchStore.Presentation(duration: store.action.duration)
  }
  private var isLoading: Bool { phase.state == .loading }
  private var snapshot: ChatPermissionBatchSnapshot? { current.displayedSnapshot(phase.data) }
  private var requiresReadback: Bool { current.requiresReadback || phase.error != nil }
  private var allAllowed: Bool { snapshot?.allAllowed == true && !requiresReadback }
  private var needsContinuation: Bool {
    allAllowed && store.action.callbackPrompt != nil && !current.hasContinued
  }

  private var status: String {
    if current.isContinuing { return String(localized: "Continuing chat…") }
    if current.isSaving { return String(localized: "Saving permissions…") }
    if isLoading { return String(localized: "Checking permissions…") }
    if requiresReadback { return String(localized: "Check permission status") }
    guard let snapshot = snapshot else {
      return String(localized: "Checking permissions…")
    }
    if !snapshot.complete { return String(localized: "Permission request unavailable") }
    if current.hasContinued && allAllowed {
      return String(localized: "Permissions allowed · Chat continued")
    }
    if needsContinuation {
      return String(localized: "Permissions allowed · Continue chat")
    }
    return String(
      localized: "\(snapshot.allowedCount) of \(store.action.items.count) permissions allowed")
  }

  var body: some View {
    let serviceCount = Set(store.action.items.map(\.connectorSlug)).count
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: String(localized: "Permissions requested"), icon: "shield-check",
        subtitle: String(
          localized: "\(serviceCount) services · \(store.action.items.count) permissions"),
        status: status
      )
    }
    .buttonStyle(.plain)
    .accessibilityIdentifier("permission-batch-review")
    .accessibilityElement(children: .contain)
    .accessibilityIdentifier("permission-batch-card")
    .sheet(isPresented: $showsDetails) {
      PermissionBatchDetails(store: store)
    }
    // Each activation is a new load request, including one whose inactive state never rendered.
    .task(id: loadsState && current.isActive ? current.activation : 0) {
      if loadsState && current.isActive { await store.loadIfNeeded() }
    }
  }
}

struct PermissionBatchDetails: View {
  let store: PermissionBatchStore
  private let read: PermissionCardRead<ChatPermissionBatchSnapshot>

  init(store: PermissionBatchStore) {
    self.store = store
    read = store.read
  }

  var body: some View {
    PermissionCardReadView(read: read) { phase in
      PermissionBatchDetailsContent(store: store, phase: phase)
    }
    .task { await store.refresh() }
  }
}

private struct PermissionBatchDetailsContent: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  let store: PermissionBatchStore
  let phase: Loadable<ChatPermissionBatchSnapshot>
  @LoadableValue private var presentation: Loadable<PermissionBatchStore.Presentation>
  @Environment(\.dismiss) private var dismiss
  @Environment(\.permissionWorkspaceName) private var workspaceName

  init(store: PermissionBatchStore, phase: Loadable<ChatPermissionBatchSnapshot>) {
    self.store = store
    self.phase = phase
    _presentation = LoadableValue(store.presentation)
  }

  private var current: PermissionBatchStore.Presentation {
    presentation.data ?? PermissionBatchStore.Presentation(duration: store.action.duration)
  }
  private var isLoading: Bool { phase.state == .loading }
  private var snapshot: ChatPermissionBatchSnapshot? { current.displayedSnapshot(phase.data) }
  private var requiresReadback: Bool { current.requiresReadback || phase.error != nil }
  private var allAllowed: Bool { snapshot?.allAllowed == true && !requiresReadback }
  private var needsContinuation: Bool {
    allAllowed && store.action.callbackPrompt != nil && !current.hasContinued
  }
  private var error: String? {
    phase.error.map(ChatRequestFailure.message(for:)) ?? current.error
  }

  var body: some View {
    OkouApprovalSheet(
      title: String(localized: "Permissions"), detents: [.large]
    ) {
      if let error = error {
        Section {
          OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
        }
      }
      if current.hasContinued {
        Section {
          OkouApprovalStatusRow(
            message: String(localized: "Permissions allowed · Your chat has continued."),
            icon: "circle-check", tone: .success)
        }
      } else if needsContinuation && error != nil {
        Section {
          OkouApprovalStatusRow(
            message: String(localized: "Permissions allowed · Chat not continued"),
            icon: "circle-alert", tone: .warning)
        }
      }
      Section {
        OkouApprovalDetailRow(
          title: "Requested",
          value: String(localized: "\(store.action.items.count) permissions"))
        OkouApprovalDetailRow(
          title: "Workspace", value: workspaceName ?? store.action.member.workspaceID)
        if let snapshot = snapshot, !requiresReadback {
          OkouApprovalDetailRow(
            title: "Status",
            value: String(
              localized: "\(snapshot.allowedCount) of \(store.action.items.count) allowed"))
        }
      } footer: {
        Text("These permissions apply to these connectors across your chats and accounts.")
          .okouSectionNote()
      }
      if let snapshot = snapshot, snapshot.complete, !requiresReadback, !allAllowed,
        !current.isContinuing
      {
        Section {
          Picker(
            "Allow new permissions for",
            selection: Binding(get: { current.duration }, set: { store.duration = $0 })
          ) {
            Text("1 hour").tag(ChatPermissionAction.Duration.hour)
            Text("24 hours").tag(ChatPermissionAction.Duration.day)
            Text("7 days").tag(ChatPermissionAction.Duration.week)
            Text("Always").tag(ChatPermissionAction.Duration.always)
          }
          .okouValuePicker()
          .disabled(current.isSaving || isLoading)
          .accessibilityIdentifier("permission-batch-duration")
        } footer: {
          if current.duration == .always {
            Text("New permissions won’t expire automatically.").okouSectionNote()
          }
        }
      }
      if let snapshot = snapshot {
        ForEach(snapshot.groups) { group in
          Section {
            ForEach(group.items) { item in
              PermissionBatchItemRow(
                group: group, item: item, verifiesGrants: !requiresReadback)
            }
          } header: {
            Text(
              verbatim:
                "\(group.metadata?.label ?? group.connectorSlug) · \(group.items.count)"
            )
            .okouSectionHeader()
          }
        }
      }
    } footer: {
      confirmation
    }
  }

  @ViewBuilder private var confirmation: some View {
    if isLoading && snapshot == nil {
      OkouLoadingRow("Checking permissions…")
    } else if requiresReadback || snapshot == nil {
      if requiresReadback {
        Text("Check the current permissions before trying again.")
          .okouSectionNote()
          .multilineTextAlignment(.center)
      }
      Button("Check permissions") { Task { await store.refresh() } }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(isLoading || current.isSaving || current.isContinuing)
    } else if snapshot?.complete != true {
      Text("These permissions are no longer available.")
        .okouSectionNote()
        .multilineTextAlignment(.center)
      Button("Done") { dismiss() }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    } else if allAllowed && !needsContinuation && !current.isSaving && !current.isContinuing {
      Button("Done") { dismiss() }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
    } else {
      if store.action.callbackPrompt != nil {
        Text("The chat will continue after confirmation.")
          .okouSectionNote()
          .multilineTextAlignment(.center)
      }
      Button {
        requireAIDataSharing { Task { [snapshot] in await store.confirm(reviewing: snapshot) } }
      } label: {
        ChatSettingsActionLabel(
          title: confirmationTitle, isBusy: current.isSaving || current.isContinuing)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(
        !current.canConfirm(store.action, reviewing: snapshot) || isLoading || phase.error != nil
      )
      .accessibilityIdentifier("permission-batch-confirm")
    }
  }

  private var confirmationTitle: LocalizedStringKey {
    if current.isContinuing { return "Continuing chat…" }
    if current.isSaving { return "Saving permissions…" }
    if needsContinuation { return "Continue chat" }
    let missing = store.action.items.count - (snapshot?.allowedCount ?? 0)
    return "Allow \(missing) permissions"
  }
}

private struct PermissionBatchItemRow: View {
  let group: ChatPermissionBatchSnapshot.Group
  let item: ChatPermissionBatchAction.Item
  let verifiesGrants: Bool

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.xs) {
      if let description = group.metadata?.permissions.first(where: { $0.name == item.permission })?
        .description
      {
        Text(verbatim: description).font(.okou(.subheadline)).textSelection(.enabled)
      }
      Text(
        item.permission == "__unknown__" ? String(localized: "Other endpoints") : item.permission
      )
      .font(.okou(.caption, design: .monospaced)).foregroundStyle(OkouColor.mutedForeground)
      .textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
      if verifiesGrants && group.allows(item) {
        Label("Already allowed", okouSymbol: "circle-check")
          .font(.okou(.caption)).foregroundStyle(OkouStatusColor.success)
        if let grant = group.grant(for: item) {
          if let expiry = grant.expiresAt {
            Text("Expires \(expiry.formatted(date: .abbreviated, time: .shortened))")
              .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
          } else {
            Text("No expiration").font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
          }
        } else {
          Text("Allowed by default").font(.okou(.caption)).foregroundStyle(
            OkouColor.mutedForeground)
        }
      } else if group.metadata?.contains(item.permission) != true {
        Text("This permission is no longer available.")
          .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
      }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
    .accessibilityElement(children: .combine)
  }
}

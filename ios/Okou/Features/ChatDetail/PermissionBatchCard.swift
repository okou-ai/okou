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
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        .okouSheetBackground()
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
    NavigationStack {
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.lg) {
          requestSummary
          if let snapshot = snapshot {
            Text("These permissions apply to these connectors across your chats and accounts.")
              .okouSectionNote()
            ForEach(snapshot.groups) { group in
              PermissionBatchGroup(group: group, verifiesGrants: !requiresReadback)
            }
          }
          if let error = error {
            Text(error).font(.okou(.footnote)).foregroundStyle(OkouColor.destructive).textSelection(
              .enabled)
          }
        }
        .padding(OkouControl.pageInset)
        .frame(maxWidth: .infinity, alignment: .leading)
      }
      .okouGroupedBackground()
      .safeAreaInset(edge: .bottom, spacing: 0) { confirmation }
      .navigationTitle("Permissions")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar { OkouCloseToolbarItem { dismiss() } }
    }
  }

  private var requestSummary: some View {
    HStack(alignment: .top, spacing: OkouSpace.md) {
      OkouLogoTile(size: OkouControl.logoTile) {
        OkouIcon("shield-check", size: OkouIconSize.standard)
          .foregroundStyle(allAllowed ? OkouStatusColor.success : OkouColor.mutedForeground)
      }
      .accessibilityHidden(true)
      VStack(alignment: .leading, spacing: OkouSpace.xs) {
        Text("\(store.action.items.count) permissions requested").font(.okou(.headline))
        Text("Workspace: \(workspaceName ?? store.action.member.workspaceID)")
          .font(.okou(.subheadline)).foregroundStyle(OkouColor.mutedForeground)
        if let snapshot = snapshot, !requiresReadback {
          Text("\(snapshot.allowedCount) of \(store.action.items.count) permissions allowed")
            .okouSectionNote()
        }
        if current.hasContinued {
          Text("Your chat has continued.").okouSectionNote()
        } else if needsContinuation && error != nil {
          Text("Permissions allowed · Chat not continued")
            .okouSectionNote()
        }
      }
    }
  }

  private var confirmation: some View {
    VStack(spacing: OkouSpace.md) {
      if isLoading && snapshot == nil {
        ProgressView("Checking permissions…").frame(minHeight: OkouControl.minimumTarget)
      } else if requiresReadback || snapshot == nil {
        if requiresReadback {
          Text("Check the current permissions before trying again.")
            .okouSectionNote()
        }
        Button("Check permissions") { Task { await store.refresh() } }
          .frame(minHeight: OkouControl.minimumTarget).disabled(
            isLoading || current.isSaving || current.isContinuing)
      } else if snapshot?.complete != true {
        Text("These permissions are no longer available.")
          .okouSectionNote()
      } else if allAllowed && !needsContinuation && !current.isSaving && !current.isContinuing {
        Button("Done") { dismiss() }
          .buttonStyle(OkouButtonStyle(isPrimary: true))
      } else {
        if !allAllowed && !current.isContinuing {
          HStack {
            Text("Allow new permissions for").font(.okou(.subheadline))
            Spacer(minLength: OkouSpace.md)
            Picker(
              "Allow new permissions for",
              selection: Binding(get: { current.duration }, set: { store.duration = $0 })
            ) {
              Text("1 hour").tag(ChatPermissionAction.Duration.hour)
              Text("24 hours").tag(ChatPermissionAction.Duration.day)
              Text("7 days").tag(ChatPermissionAction.Duration.week)
              Text("Always").tag(ChatPermissionAction.Duration.always)
            }
            .okouValuePicker().labelsHidden()
            .disabled(current.isSaving || isLoading)
            .accessibilityIdentifier("permission-batch-duration")
          }
          .frame(minHeight: OkouControl.minimumTarget)
          if current.duration == .always {
            Text("New permissions won’t expire automatically.")
              .okouSectionNote()
          }
        }
        Button {
          Task { [snapshot] in await store.confirm(reviewing: snapshot) }
        } label: {
          ChatSettingsActionLabel(
            title: confirmationTitle, isBusy: current.isSaving || current.isContinuing)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true))
        .disabled(
          !current.canConfirm(store.action, reviewing: snapshot) || isLoading
            || phase.error != nil
        )
        .accessibilityIdentifier("permission-batch-confirm")
        if store.action.callbackPrompt != nil {
          Text("The chat will continue after confirmation.")
            .okouSectionNote().multilineTextAlignment(.center)
        }
      }
    }
    .frame(maxWidth: .infinity)
    .padding(.horizontal, OkouControl.pageInset)
    .padding(.top, OkouSpace.md).padding(.bottom, OkouSpace.sm)
    .background(OkouGroupedColor.background)
    .overlay(alignment: .top) { Divider() }
  }

  private var confirmationTitle: LocalizedStringKey {
    if current.isContinuing { return "Continuing chat…" }
    if current.isSaving { return "Saving permissions…" }
    if needsContinuation { return "Continue chat" }
    let missing = store.action.items.count - (snapshot?.allowedCount ?? 0)
    return "Allow \(missing) permissions"
  }
}

private struct PermissionBatchGroup: View {
  let group: ChatPermissionBatchSnapshot.Group
  let verifiesGrants: Bool

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.md) {
      HStack(spacing: OkouSpace.ten) {
        OkouIcon("link", size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.mutedForeground).accessibilityHidden(true)
        Text(group.metadata?.label ?? group.connectorSlug).font(.okou(.headline))
        Spacer(minLength: 0)
        Text("\(group.items.count) permissions").font(.okou(.caption)).foregroundStyle(
          OkouColor.mutedForeground)
      }
      ForEach(group.items) { item in
        Divider()
        permission(item)
      }
    }
    .padding(OkouSpace.lg)
    .frame(maxWidth: .infinity, alignment: .leading)
    .modifier(OkouSurfaceStyle())
  }

  private func permission(_ item: ChatPermissionBatchAction.Item) -> some View {
    VStack(alignment: .leading, spacing: OkouSpace.xs) {
      if let description = group.metadata?.permissions.first(where: { $0.name == item.permission })?
        .description
      {
        Text(description).font(.okou(.subheadline)).textSelection(.enabled)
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

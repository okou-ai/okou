import CCState
import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

@MainActor
final class RemoteDeviceApprovalStore {
  enum Outcome: Equatable { case requested, cancelled, allowed, continued }

  struct Presentation: Equatable {
    var outcome: Outcome = .requested
    var working = false
    var failed = false
  }

  let action: ChatRemoteDeviceApprovalAction
  let resources: RemoteDeviceResources
  let presentation: Computed<Presentation>
  private let graph: CCState.Store
  private let thread: ChatThread
  private let commands: ChatCommands
  private let didContinue: @MainActor () async -> Void
  private let didFail: @MainActor (Error) -> Void
  private let didInteract: @MainActor (RemoteDeviceApprovalStore) -> Void
  private let state = CCState.State(Presentation())
  private var task: Task<Void, Never>?
  private var active = false

  init(
    action: ChatRemoteDeviceApprovalAction, resources: RemoteDeviceResources,
    graph: CCState.Store, thread: ChatThread, commands: ChatCommands,
    didContinue: @escaping @MainActor () async -> Void,
    didFail: @escaping @MainActor (Error) -> Void,
    didInteract: @escaping @MainActor (RemoteDeviceApprovalStore) -> Void
  ) {
    self.action = action
    self.resources = resources
    self.graph = graph
    self.thread = thread
    self.commands = commands
    self.didContinue = didContinue
    self.didFail = didFail
    self.didInteract = didInteract
    let state = state
    presentation = Computed { try $0(state) }
  }

  func activate() { active = true }

  func deactivate() {
    active = false
    task?.cancel()
  }

  func cancel() {
    guard active, task == nil, (try? graph.get(state).outcome) == .requested else { return }
    didInteract(self)
    update { $0.outcome = .cancelled }
  }

  func confirm() async {
    guard active, task == nil else { return }
    didInteract(self)
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      await performConfirmation()
    }
    self.task = task
    await task.value
    self.task = nil
  }

  private func performConfirmation() async {
    update {
      $0.working = true
      $0.failed = false
    }
    defer { update { $0.working = false } }
    do {
      let outcome = try graph.get(state).outcome
      if outcome == .requested {
        try await resources.approve(action)
        update { $0.outcome = .allowed }
      } else if outcome != .allowed {
        return
      }
      try Task.checkCancellation()
      if let prompt = action.callbackPrompt {
        _ = try await commands.send(
          thread: thread, text: prompt, clientEventID: action.id.uuidString.lowercased())
        update { $0.outcome = .continued }
      }
      await didContinue()
    } catch {
      if !Task.isCancelled {
        update { $0.failed = true }
        didFail(error)
      }
    }
  }

  private func update(_ change: (inout Presentation) -> Void) {
    do {
      try graph.set(
        state,
        update: { current in
          var next = current
          change(&next)
          return next
        })
    } catch { didFail(error) }
  }
}

struct RemoteDeviceApprovalCard: View {
  let store: RemoteDeviceApprovalStore
  let loadsState: Bool

  var body: some View {
    if loadsState {
      RemoteDeviceApprovalCardContent(store: store)
    } else {
      ChatCardSummary(
        title: String(localized: "Remote device access"), icon: "monitor",
        subtitle: nil,
        status: String(localized: "Loading request…"),
        showsDisclosure: false
      )
    }
  }
}

private struct RemoteDeviceApprovalCardContent: View {
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing
  let store: RemoteDeviceApprovalStore
  @LoadableValue private var directory: Loadable<[ChatRemoteDevice]>
  @ResolvedValue private var presentation: RemoteDeviceApprovalStore.Presentation?
  @State private var showsDetails = false

  init(store: RemoteDeviceApprovalStore) {
    self.store = store
    _directory = LoadableValue(task: store.resources.directory, keepLast: true)
    _presentation = ResolvedValue(store.presentation)
  }

  var body: some View {
    let value = presentation ?? .init()
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: String(localized: "Remote device access"), icon: "monitor",
        subtitle: device?.displayName, status: status(value))
    }
    .buttonStyle(.plain)
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(
        title: String(localized: "Remote device access")
      ) {
        if value.failed {
          Section {
            OkouApprovalStatusRow(
              message: value.outcome == .allowed
                ? String(localized: "Device access was granted. The task could not continue.")
                : String(localized: "Could not save the device change."),
              icon: "circle-alert", tone: .destructive)
          }
        } else if value.outcome == .allowed || value.outcome == .continued {
          Section {
            OkouApprovalStatusRow(
              message: status(value), icon: "circle-check", tone: .success)
          }
        } else if value.outcome == .cancelled {
          Section {
            OkouApprovalStatusRow(
              message: String(localized: "Cancelled"), icon: "circle-x", tone: .muted)
          }
        }
        Section {
          if let device {
            OkouApprovalDetailRow(title: "Device", value: device.displayName)
          }
          OkouApprovalDetailRow(
            title: "Access scope",
            value: accessScope)
        }
        Section {
          Text(verbatim: store.action.reason)
            .font(.okou(.body))
            .textSelection(.enabled)
        } header: {
          Text("Purpose").okouSectionHeader()
        }
      } footer: {
        actions(value)
      }
    }
  }

  private func status(_ value: RemoteDeviceApprovalStore.Presentation) -> String {
    switch value.outcome {
    case .cancelled: return String(localized: "Cancelled")
    case .continued: return String(localized: "Chat continued")
    case .allowed: return String(localized: "Device access granted")
    case .requested:
      if value.working { return String(localized: "Updating access…") }
      if value.failed { return String(localized: "Check request status") }
      if device != nil { return String(localized: "Waiting for your confirmation") }
      if case .loading = directory { return String(localized: "Loading request…") }
      return String(localized: "This device is unavailable.")
    }
  }

  @ViewBuilder private func actions(_ value: RemoteDeviceApprovalStore.Presentation) -> some View {
    switch value.outcome {
    case .requested:
      if device != nil {
        decisionButtons(working: value.working)
      } else if case .loading = directory {
        OkouLoadingRow("Loading request…")
      } else {
        Text("This device is unavailable.").okouSectionNote()
      }
    case .cancelled:
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    case .allowed, .continued:
      if value.outcome == .allowed && store.action.callbackPrompt != nil {
        Button("Continue task") { requireAIDataSharing { Task { await store.confirm() } } }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
          .disabled(value.working)
      } else {
        Button("Done") { showsDetails = false }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      }
    }
  }

  private var accessScope: String {
    if store.action.service == .network {
      return String(localized: "Forward TCP ports for 1 hour")
    }
    if store.action.service == .control || device?.services != nil {
      return String(localized: "Control this computer for 1 hour")
    }
    return String(localized: "1 hour · All connections on this device")
  }

  private var device: ChatRemoteDevice? {
    guard case .hasData(let devices) = directory else { return nil }
    return devices.first { $0.id == store.action.deviceID && $0.permitsRequest(store.action) }
  }

  private func decisionButtons(working: Bool) -> some View {
    HStack(spacing: OkouSpace.sm) {
      Button("Cancel") {
        store.cancel()
        showsDetails = false
      }
      .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
      .disabled(working)
      Button {
        requireAIDataSharing { Task { await store.confirm() } }
      } label: {
        ChatSettingsActionLabel(title: "Allow for 1 hour", isBusy: working)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
      .disabled(working)
    }
  }
}

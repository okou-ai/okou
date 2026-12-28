import CCState
import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

@MainActor
final class RemoteDeviceApprovalStore {
  enum Outcome: Equatable, Sendable {
    case requested, cancelled, allowed, continued, rejected, revoked, loading, retry

    init(_ receipt: ChatInputReceipt) {
      switch receipt {
      case .sent: self = .continued
      case .rejected: self = .rejected
      case .revoked: self = .revoked
      }
    }
  }

  struct Presentation: Equatable {
    var outcome: Outcome = .requested
    var duration: ChatRemoteDevices.Policy = .oneHour
    var working = false
    var failure: Outcome?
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
  private let localOutcome: Computed<Outcome>
  private let available = CCState.State(false)
  private var readTask: Task<Outcome, Error>?
  private(set) lazy var outcome = makeOutcome()

  init(
    action: ChatRemoteDeviceApprovalAction, resources: RemoteDeviceResources,
    graph: CCState.Store, thread: ChatThread, commands: ChatCommands,
    inputReceipts: Computed<[String: ChatInputReceipt]>?,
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
    presentation = Computed { get in try get(state) }
    localOutcome = Computed { get in
      if action.batch == nil, action.callbackPrompt != nil, let inputReceipts,
        let receipt = try get(inputReceipts)[action.id.uuidString.lowercased()]
      {
        return Outcome(receipt)
      }
      return try get(state).outcome
    }
  }

  private func makeOutcome() -> Computed<Task<Outcome, Error>> {
    Computed { [weak self] get, options in
      guard let self, try get(available) else { throw CancellationError() }
      let local = try get(localOutcome)
      let directory = try get(resources.directory)
      let service = commands.remoteDevices
      let signal = options.signal
      let task = Task<Outcome, Error> { @MainActor [action] in
        guard local == .requested, action.batch == nil else { return local }
        let devices = try await directory.value
        try Task.checkCancellation()
        try signal.checkCancellation()
        guard let device = devices.first(where: { $0.id == action.deviceID }),
          device.hasAccess(for: action, at: .now)
        else { return .requested }
        guard action.callbackPrompt != nil else { return .allowed }
        let receipt = try await service.continuationReceipt(action)
        try Task.checkCancellation()
        try signal.checkCancellation()
        if let receipt { return Outcome(receipt) }
        return device.hasAccess(for: action, at: .now) ? .allowed : .requested
      }
      readTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  private var active: Bool { (try? graph.get(available)) == true }

  func activate() {
    do { try graph.set(available, true) } catch { didFail(error) }
  }

  func deactivate() {
    readTask?.cancel()
    task?.cancel()
    do { try graph.set(available, false) } catch { didFail(error) }
  }

  func cancel() {
    guard active, task == nil, (try? graph.get(state).outcome) == .requested else { return }
    didInteract(self)
    update { $0.outcome = .cancelled }
  }

  func select(_ duration: ChatRemoteDevices.Policy) {
    guard active, task == nil else { return }
    update { $0.duration = duration }
  }

  func retry() {
    guard active, task == nil else { return }
    resources.refresh()
  }

  func confirm(_ step: Outcome) async {
    guard active, task == nil, step == .requested || step == .allowed else { return }
    didInteract(self)
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      await performConfirmation(step)
    }
    self.task = task
    await task.value
    self.task = nil
  }

  // A directory notification or a late chat receipt can replace the read while it is pending.
  private func currentOutcome() async throws -> Outcome {
    while active {
      let read = try graph.get(outcome)
      let result = await read.result
      try Task.checkCancellation()
      if try graph.get(outcome) == read { return try result.get() }
    }
    throw CancellationError()
  }

  private func performConfirmation(_ step: Outcome) async {
    update {
      $0.working = true
      $0.failure = nil
    }
    defer { update { $0.working = false } }
    var attempted: Outcome?
    do {
      // The user's tap authorizes only the displayed step. Never turn Continue into a grant.
      if action.batch == nil { resources.refresh() }
      guard try await currentOutcome() == step else { return }
      if step == .requested {
        let duration = try graph.get(presentation).duration
        attempted = .requested
        try await resources.approve(action, duration: duration)
        try Task.checkCancellation()
        attempted = nil
        if action.batch != nil { update { $0.outcome = .allowed } }
      }
      if let prompt = action.callbackPrompt {
        guard try await currentOutcome() == .allowed else { return }
        attempted = .allowed
        let id = action.id.uuidString.lowercased()
        _ = try await commands.send(
          thread: thread, text: prompt, clientEventID: id, chatThreadSortEventID: id)
        try Task.checkCancellation()
        update { $0.outcome = .continued }
      }
      await didContinue()
    } catch {
      if !Task.isCancelled {
        if let attempted {
          update { $0.failure = attempted }
          if action.batch == nil { resources.refresh() }
        }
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
  @LoadableValue private var outcome: Loadable<RemoteDeviceApprovalStore.Outcome>
  @ResolvedValue private var presentation: RemoteDeviceApprovalStore.Presentation?
  @State private var showsDetails = false

  init(store: RemoteDeviceApprovalStore) {
    self.store = store
    _directory = LoadableValue(task: store.resources.directory, keepLast: true)
    _presentation = ResolvedValue(store.presentation)
    _outcome = LoadableValue(task: store.outcome)
  }

  private var displayed: RemoteDeviceApprovalStore.Presentation {
    var value = presentation ?? .init()
    switch outcome {
    case .hasData(let result): value.outcome = result
    case .loading: value.outcome = .loading
    case .hasError: value.outcome = .retry
    }
    return value
  }

  var body: some View {
    let value = displayed
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: String(localized: "Remote device access"), icon: "monitor",
        subtitle: summary, status: status(value), wrapsDetails: store.action.batch != nil)
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(
        title: String(localized: "Remote device access"), detents: [.large]
      ) {
        if value.failure == value.outcome {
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
        } else if value.outcome == .rejected {
          Section {
            OkouApprovalStatusRow(
              message: status(value), icon: "circle-alert", tone: .destructive)
          }
        } else if value.outcome == .cancelled || value.outcome == .revoked {
          Section {
            OkouApprovalStatusRow(message: status(value), icon: "circle-x", tone: .muted)
          }
        }
        if let batch = store.action.batch {
          ForEach(deviceIDs, id: \.self) { id in
            let host = devices.first { $0.id == id }
            Section {
              ForEach(batch.items.filter { $0.deviceId == id }, id: \.service) { item in
                VStack(alignment: .leading, spacing: OkouSpace.sm) {
                  Text(item.operations.map(operationTitle).joined(separator: " · "))
                  Text(verbatim: item.reason).font(.okou(.footnote)).textSelection(.enabled)
                  if let host, let grants = item.grants(on: host) {
                    if grants.allSatisfy({ $0.action == "allow" }) {
                      Text("Device access granted").okouSectionNote()
                    }
                  } else {
                    Text("This device is unavailable.").okouSectionNote()
                  }
                }
              }
            } header: {
              Text(verbatim: host?.displayName ?? id.uuidString).okouSectionHeader()
            }
          }
        } else {
          Section {
            if let device { OkouApprovalDetailRow(title: "Device", value: device.displayName) }
            OkouApprovalDetailRow(title: "Access scope", value: accessScope)
          }
          Section {
            Text(verbatim: store.action.reason).font(.okou(.body)).textSelection(.enabled)
          } header: {
            Text("Purpose").okouSectionHeader()
          }
        }
      } footer: {
        if value.outcome == .requested && !choices.isEmpty {
          LabeledContent("Allow for") {
            Picker(
              "",
              selection: Binding(get: { value.duration }, set: { store.select($0) })
            ) {
              ForEach(choices, id: \.self) { option in
                Text(durationTitle(option)).tag(option)
              }
            }
            .labelsHidden()
            .okouValuePicker()
            .disabled(value.working || choices == [value.duration])
          }
          Text("Allow across your chats.").okouSectionNote()
        }
        actions(value)
      }
    }
  }

  private func status(_ value: RemoteDeviceApprovalStore.Presentation) -> String {
    switch value.outcome {
    case .loading: return String(localized: "Loading request…")
    case .retry: return String(localized: "Check request status")
    case .cancelled: return String(localized: "Cancelled")
    case .continued: return String(localized: "Chat continued")
    case .rejected: return String(localized: "Continuation rejected", table: "Computers")
    case .revoked: return String(localized: "Continuation withdrawn", table: "Computers")
    case .allowed: return String(localized: "Device access granted")
    case .requested:
      if value.working { return String(localized: "Updating access…") }
      if value.failure == value.outcome { return String(localized: "Check request status") }
      if store.action.batchGranted(in: devices) {
        return String(localized: "Device access granted")
      }
      if !choices.isEmpty { return String(localized: "Waiting for your confirmation") }
      if case .loading = directory { return String(localized: "Loading request…") }
      return String(localized: "This device is unavailable.")
    }
  }

  @ViewBuilder private func actions(_ value: RemoteDeviceApprovalStore.Presentation) -> some View {
    switch value.outcome {
    case .loading: OkouLoadingRow("Loading request…")
    case .retry:
      Button("Retry") { store.retry() }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
    case .requested:
      if store.action.batchGranted(in: devices) {
        Button("Done") { showsDetails = false }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      } else if !choices.isEmpty {
        decisionButtons(working: value.working || !choices.contains(value.duration))
      } else if case .loading = directory {
        OkouLoadingRow("Loading request…")
      } else {
        Text("This device is unavailable.").okouSectionNote()
      }
    case .cancelled, .rejected, .revoked:
      Button("Done") { showsDetails = false }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
    case .allowed, .continued:
      if value.outcome == .allowed && store.action.callbackPrompt != nil {
        Button("Continue task") { requireAIDataSharing { Task { await store.confirm(.allowed) } } }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
          .disabled(value.working)
      } else {
        Button("Done") { showsDetails = false }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      }
    }
  }

  private var devices: [ChatRemoteDevice] {
    guard case .hasData(let rows) = directory else { return [] }
    return rows
  }

  private var choices: [ChatRemoteDevices.Policy] {
    store.action.choices(in: devices)
  }

  private var deviceIDs: [UUID] {
    var seen = Set<UUID>()
    return (store.action.batch?.items ?? []).compactMap { item in
      seen.insert(item.deviceId).inserted ? item.deviceId : nil
    }
  }

  private var summary: String? {
    guard let batch = store.action.batch else { return device?.displayName }
    return String(localized: "\(deviceIDs.count) devices · \(batch.items.count) permissions")
  }

  private func durationTitle(_ policy: ChatRemoteDevices.Policy) -> LocalizedStringKey {
    switch policy {
    case .oneHour: "1 hour"
    case .twentyFourHours: "24 hours"
    case .sevenDays: "\(7) days"
    case .fourteenDays: "\(14) days"
    case .thirtyDays: "\(30) days"
    case .always: "Always"
    case .denied: "Deny"
    }
  }

  private func operationTitle(_ name: String) -> String {
    switch name {
    case "exec": String(localized: "Run commands")
    case "fs": String(localized: "Access files")
    case "forward": String(localized: "Forward any reachable TCP port")
    case "desktop": String(localized: "Remote desktop")
    case "resources": String(localized: "Resources")
    default: name
    }
  }

  private var accessScope: String {
    if store.action.service == .network { return operationTitle("forward") }
    return (device?.control ?? []).map { operationTitle($0.service ?? "resources") }
      .joined(separator: " · ")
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
        requireAIDataSharing { Task { await store.confirm(.requested) } }
      } label: {
        ChatSettingsActionLabel(title: "Allow", isBusy: working)
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
      .disabled(working)
    }
  }
}

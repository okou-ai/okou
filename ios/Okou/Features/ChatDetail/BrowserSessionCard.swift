import CCState
import CCStateSwiftUI
import ChatData
import SwiftUI

/// Owns the cached Cloud Browser session lookup and explicit resume/lease operations.
@MainActor
final class BrowserSessionStore {
  struct Presentation: Equatable {
    var isActive = false
    var isWorking = false
    var error: String?
  }

  private struct Attempt: Equatable {
    var isWorking = false
    var error: String?
  }

  let action: ChatBrowserSessionAction
  let stateStore: CCState.Store
  let presentation: Computed<Presentation>
  private let active = CCState.State(false)
  private let attempt = CCState.State(Attempt())
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let client: APIClient
  private let didFail: @MainActor (Error) -> Void
  private var readTask: Task<ChatBrowserSessionLookup, Error>?
  private var operation: Task<Void, Never>?
  private var generation = UUID()
  private var closed = false

  var isActive: Bool { value(of: active) }

  init(
    action: ChatBrowserSessionAction, client: APIClient, graph: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.action = action
    self.client = client
    stateStore = graph
    self.didFail = didFail
    let revision = revision
    reload = Command { context in try context.set(revision, update: { $0 + 1 }) }
    let active = active
    let attempt = attempt
    presentation = Computed { get in
      let isActive = try get(active)
      let current = try get(attempt)
      return Presentation(isActive: isActive, isWorking: current.isWorking, error: current.error)
    }
  }

  lazy var session = makeSession()

  private func makeSession() -> Computed<Task<ChatBrowserSessionLookup, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let task = Task<ChatBrowserSessionLookup, Error> { @MainActor [action, weak self] in
        do {
          try Task.checkCancellation()
          let lookup = try await client.browserSession(threadID: action.threadID)
          try Task.checkCancellation()
          try signal.checkCancellation()
          return lookup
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

  func invalidate() {
    guard !closed else { return }
    readTask?.cancel()
    do { try stateStore.set(reload) } catch { didFail(error) }
  }

  func refresh() async {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return }
    update { $0.error = nil }
    invalidate()
    do { _ = try await read() } catch {}
  }

  enum Action { case open, lease }

  func perform(_ kind: Action) async {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return }
    update { $0 = Attempt(isWorking: true, error: nil) }
    let generation = generation
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      defer {
        if self.generation == generation {
          update { $0.isWorking = false }
          operation = nil
        }
      }
      do {
        switch kind {
        case .open:
          _ = try await client.openBrowserSession(threadID: action.threadID)
        case .lease:
          _ = try await client.leaseBrowserSession(threadID: action.threadID)
        }
        try checkOwner(generation)
        invalidate()
        _ = try await read()
      } catch is CancellationError {
      } catch {
        guard !closed, self.generation == generation, !Task.isCancelled else { return }
        update { $0.error = ChatRequestFailure.message(for: error) }
        didFail(error)
      }
    }
    operation = task
    await task.value
  }

  private func read() async throws -> ChatBrowserSessionLookup {
    let generation = generation
    try checkOwner(generation)
    let task = try stateStore.get(session)
    let result = await task.result
    try checkOwner(generation)
    return try result.get()
  }

  private func checkOwner(_ generation: UUID) throws {
    try Task.checkCancellation()
    guard !closed, isActive, self.generation == generation else { throw CancellationError() }
  }

  func deactivate() {
    write(active, false)
    generation = UUID()
    readTask?.cancel()
    readTask = nil
    operation?.cancel()
    operation = nil
    update { $0.isWorking = false }
  }

  func close() {
    closed = true
    deactivate()
    do { try stateStore.set(lifetime, false) } catch { didFail(error) }
  }

  private func value<Value>(of signal: Signal<Value>) -> Value {
    do { return try stateStore.get(signal) } catch {
      preconditionFailure("Cannot read browser session graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update browser session graph: \(error)")
    }
  }

  private func update(_ mutation: (inout Attempt) -> Void) {
    var next = value(of: attempt)
    mutation(&next)
    write(attempt, next)
  }

  isolated deinit {
    readTask?.cancel()
    operation?.cancel()
  }
}

struct BrowserSessionCard: View {
  let store: BrowserSessionStore
  let loadsState: Bool
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.stateStore) {
      BrowserSessionCardPhase(store: store, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { Task { await store.refresh() } }
    }
    .accessibilityElement(children: .contain)
  }
}

private struct BrowserSessionCardPhase: View {
  let store: BrowserSessionStore
  let loadsState: Bool
  @LoadableValue private var presentation: Loadable<BrowserSessionStore.Presentation>

  init(store: BrowserSessionStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _presentation = LoadableValue(store.presentation)
  }

  var body: some View {
    if loadsState, let current = presentation.data, current.isActive {
      BrowserSessionCardValue(store: store, presentation: current)
    } else {
      BrowserSessionCardContent(
        action: store.action, lookup: nil, loading: true, working: false, error: nil,
        perform: { _ in }, refresh: {})
    }
  }
}

private struct BrowserSessionCardValue: View {
  let store: BrowserSessionStore
  let presentation: BrowserSessionStore.Presentation
  @LoadableValue private var value: Loadable<ChatBrowserSessionLookup>

  init(store: BrowserSessionStore, presentation: BrowserSessionStore.Presentation) {
    self.store = store
    self.presentation = presentation
    _value = LoadableValue(task: store.session, keepLast: true)
  }

  var body: some View {
    BrowserSessionCardContent(
      action: store.action, lookup: value.error == nil ? value.data : nil,
      loading: value.state == .loading, working: presentation.isWorking,
      error: value.error.map(ChatRequestFailure.message(for:)) ?? presentation.error,
      perform: store.perform, refresh: store.refresh
    )
  }
}

private struct BrowserSessionCardContent: View {
  let action: ChatBrowserSessionAction
  let lookup: ChatBrowserSessionLookup?
  let loading: Bool
  let working: Bool
  let error: String?
  let perform: (BrowserSessionStore.Action) async -> Void
  let refresh: () async -> Void
  @State private var showsDetails = false
  @State private var liveViewerURL: URL?

  private var session: ChatBrowserSession? {
    guard case .session(let value) = lookup else { return nil }
    return value
  }

  var body: some View {
    Button {
      showsDetails = true
    } label: {
      ChatCardSummary(
        title: String(localized: "Cloud Browser"), icon: "globe",
        subtitle: session?.name, status: summaryStatus
      )
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityIdentifier("browser-session-card")
    .sheet(isPresented: $showsDetails) {
      OkouApprovalSheet(
        title: String(localized: "Cloud Browser")
      ) {
        if let error {
          Section {
            OkouApprovalStatusRow(message: error, icon: "circle-alert", tone: .destructive)
          }
        }
        if case .unauthorized = lookup {
          Section {
            OkouApprovalStatusRow(
              message: String(
                localized: "Enable Cloud Browser for this chat to inspect the live window."),
              icon: "lock", tone: .warning)
          }
        } else if let session {
          Section {
            OkouApprovalDetailRow(
              title: "Status",
              value: session.status == .active
                ? String(localized: "Live") : String(localized: "Stopped"))
            OkouApprovalDetailRow(title: "Session", value: session.name)
            if let expiresAt = session.idleExpiresAt {
              OkouApprovalDetailRow(
                title: "Idle lease",
                value: expiresAt.formatted(date: .omitted, time: .shortened))
            }
          } footer: {
            Text("The browser shares your workspace login profile and keeps tabs open across runs.")
              .okouSectionNote()
          }
        } else if case .missing = lookup {
          Section {
            OkouApprovalStatusRow(
              message: String(localized: "This browser session is currently stopped."),
              icon: "globe", tone: .muted)
          }
        }
        Section {
          OkouApprovalLinkRow(title: "Open on Web", destination: action.originalURL)
        }
      } footer: {
        footerActions
      }
      .sheet(
        isPresented: Binding(
          get: { liveViewerURL != nil },
          set: { if !$0 { liveViewerURL = nil } })
      ) {
        if let liveViewerURL {
          ConnectorSafariView(url: liveViewerURL) {
            self.liveViewerURL = nil
            Task { await refresh() }
          }
        }
      }
    }
  }

  private var summaryStatus: String {
    if working { return String(localized: "Updating browser…") }
    if loading { return String(localized: "Loading session…") }
    if error != nil { return String(localized: "Check browser status") }
    switch lookup {
    case .session(let session):
      return session.status == .active
        ? String(localized: "Live · Open viewer") : String(localized: "Stopped · Resume")
    case .unauthorized: return String(localized: "Authorization required")
    case .missing, nil: return String(localized: "Session unavailable")
    }
  }

  @ViewBuilder private var footerActions: some View {
    if loading {
      OkouLoadingRow("Loading session…")
    } else if let session {
      if session.status == .active {
        HStack(spacing: OkouSpace.sm) {
          Button {
            Task { await perform(.lease) }
          } label: {
            ChatSettingsActionLabel(title: "Extend lease", isBusy: working)
          }
          .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
          .disabled(working)
          Button("Open live view") {
            liveViewerURL = session.liveUrl ?? session.viewerUrl
          }
          .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
          .disabled(working)
          .accessibilityIdentifier("browser-session-open-live")
        }
      } else {
        Button {
          Task { await perform(.open) }
        } label: {
          ChatSettingsActionLabel(title: "Resume browser", isBusy: working)
        }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
        .disabled(working)
        .accessibilityIdentifier("browser-session-resume")
      }
    } else {
      Button("Check status") { Task { await refresh() } }
        .buttonStyle(OkouButtonStyle(isPrimary: false, isCapsule: true))
        .disabled(working)
    }
  }
}

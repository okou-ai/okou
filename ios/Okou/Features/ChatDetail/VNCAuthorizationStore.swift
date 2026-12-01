import CCState
import ChatData
import ChatDomain
import Foundation

/// Owns the cached VNC authorization read and explicit approve/revoke operation for one card.
@MainActor
final class VNCAuthorizationStore {
  struct Presentation: Equatable {
    var isActive = false
    var isWorking = false
    var error: String?
  }

  private struct Attempt: Equatable {
    var isWorking = false
    var error: String?
  }

  enum Decision { case approve, revoke }

  let action: ChatVNCAuthorizationAction
  let stateStore: CCState.Store
  let presentation: Computed<Presentation>
  private let active = CCState.State(false)
  private let attempt = CCState.State(Attempt())
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let threadID: String
  private let client: APIClient
  private let didFail: @MainActor (Error) -> Void
  private let didContinue: @MainActor () async -> Void
  private let didRetainInteraction: @MainActor (VNCAuthorizationStore) -> Void
  private var readTask: Task<ChatVNCAuthorization, Error>?
  private var operation: Task<Void, Never>?
  private var generation = UUID()
  private var closed = false

  var isActive: Bool { value(of: active) }
  var isWorking: Bool { value(of: attempt).isWorking }
  var error: String? { value(of: attempt).error }

  init(
    action: ChatVNCAuthorizationAction, threadID: String, client: APIClient,
    graph: CCState.Store, didFail: @escaping @MainActor (Error) -> Void,
    didContinue: @escaping @MainActor () async -> Void,
    didRetainInteraction: @escaping @MainActor (VNCAuthorizationStore) -> Void = { _ in }
  ) {
    self.action = action
    stateStore = graph
    self.threadID = threadID.lowercased()
    self.client = client
    self.didFail = didFail
    self.didContinue = didContinue
    self.didRetainInteraction = didRetainInteraction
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

  lazy var request = makeRequest()

  private func makeRequest() -> Computed<Task<ChatVNCAuthorization, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      guard action.threadID == threadID else {
        throw ChatError.invalidContract("This authorization belongs to a different chat.")
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let task = Task<ChatVNCAuthorization, Error> { @MainActor [action, weak self] in
        do {
          try Task.checkCancellation()
          let value = try await client.vncAuthorization(action)
          try Task.checkCancellation()
          try signal.checkCancellation()
          return value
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

  func read() async throws -> ChatVNCAuthorization {
    let generation = generation
    try checkOwner(generation)
    var task = try stateStore.get(request)
    while true {
      let result = await task.result
      try checkOwner(generation)
      let latest = try stateStore.get(request)
      if latest != task {
        task = latest
        continue
      }
      return try result.get()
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

  func decide(_ decision: Decision) async {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return }
    didRetainInteraction(self)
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
        invalidate()
        let current = try await read()
        try checkOwner(generation)
        switch decision {
        case .approve:
          let status = current.effectiveStatus(at: .now)
          if status == .approved && !current.continuationPending { return }
          guard status == .pending || (status == .approved && current.continuationPending),
            current.approvalBlockedReason == nil
          else {
            throw ChatError.invalidContract("This request cannot be approved right now.")
          }
          _ = try await client.approveVNCAuthorization(action)
        case .revoke:
          guard current.status == .approved else {
            throw ChatError.invalidContract("This access can no longer be revoked.")
          }
          _ = try await client.revokeVNCAuthorization(action)
        }
        try checkOwner(generation)
        invalidate()
        _ = try await read()
        try checkOwner(generation)
        await didContinue()
      } catch is CancellationError {
      } catch {
        guard !closed, self.generation == generation, !Task.isCancelled else { return }
        update { $0.error = ChatRequestFailure.message(for: error) }
        didFail(error)
        invalidate()
      }
    }
    operation = task
    await task.value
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
      preconditionFailure("Cannot read the VNC access card graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update the VNC access card graph: \(error)")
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

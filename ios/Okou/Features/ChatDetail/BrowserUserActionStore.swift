import CCState
import ChatData
import ChatDomain
import Foundation

/// Owns the Browser input request read, preflight check, value submission, and callback continuation.
@MainActor
final class BrowserUserActionStore {
  static let cancellationPrompt = "The user cancelled the browser input request."

  struct Presentation: Equatable {
    var isActive = false
    var isWorking = false
    var isPreflighting = false
    var preflightFailed = false
    var error: String?
  }

  private struct Attempt: Equatable {
    var isWorking = false
    var isPreflighting = false
    var preflightFailed = false
    var error: String?
  }

  let link: ChatBrowserUserActionLink
  let stateStore: CCState.Store
  let presentation: Computed<Presentation>
  private let active = CCState.State(false)
  private let attempt = CCState.State(Attempt())
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let thread: ChatThread
  private let commands: ChatCommands
  private let client: APIClient
  private let didFail: @MainActor (Error) -> Void
  private let didContinue: @MainActor () async -> Void
  private let didRetainInteraction: @MainActor (BrowserUserActionStore) -> Void
  private var readTask: Task<ChatBrowserUserActionLookup, Error>?
  private var operation: Task<ChatBrowserUserAction.State?, Never>?
  private var generation = UUID()
  private var closed = false

  var isActive: Bool { value(of: active) }

  init(
    link: ChatBrowserUserActionLink, thread: ChatThread, commands: ChatCommands,
    client: APIClient, graph: CCState.Store, didFail: @escaping @MainActor (Error) -> Void,
    didContinue: @escaping @MainActor () async -> Void,
    didRetainInteraction: @escaping @MainActor (BrowserUserActionStore) -> Void = { _ in }
  ) {
    self.link = link
    self.thread = thread
    self.commands = commands
    self.client = client
    stateStore = graph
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
      return Presentation(
        isActive: isActive, isWorking: current.isWorking, isPreflighting: current.isPreflighting,
        preflightFailed: current.preflightFailed, error: current.error)
    }
  }

  lazy var lookup = makeLookup()

  private func makeLookup() -> Computed<Task<ChatBrowserUserActionLookup, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let task = Task<ChatBrowserUserActionLookup, Error> { @MainActor [link, weak self] in
        do {
          try Task.checkCancellation()
          let value = try await client.browserUserAction(link)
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
    update {
      $0.error = nil
      $0.preflightFailed = false
    }
    invalidate()
    do { _ = try await read() } catch {}
  }

  func preflight() async -> ChatBrowserUserAction? {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return nil }
    update {
      $0.isPreflighting = true
      $0.preflightFailed = false
      $0.error = nil
    }
    let generation = generation
    defer {
      if self.generation == generation {
        update { $0.isPreflighting = false }
      }
    }
    do {
      let verified = try await client.preflightBrowserUserAction(link)
      try checkOwner(generation)
      if verified == nil {
        update { $0.preflightFailed = true }
      }
      return verified
    } catch is CancellationError {
      return nil
    } catch {
      guard !closed, self.generation == generation, !Task.isCancelled else { return nil }
      update { $0.error = ChatRequestFailure.message(for: error) }
      didFail(error)
      return nil
    }
  }

  func submit(values: [ChatBrowserUserActionSubmission]) async -> Bool {
    let result = await runOperation { [self] in
      let updated = try await client.applyBrowserUserAction(link, values: values)
      try checkOwner(generation)
      if updated.state == .succeeded && updated.callbackDelivered != true {
        _ = try await commands.send(
          thread: thread, text: link.callbackPrompt,
          clientEventID: updated.callbackIds.success.clientEventId.lowercased())
      }
      return updated.state
    }
    return result == .succeeded
  }

  func cancelRequest() async {
    _ = await runOperation { [self] in
      let updated = try await client.cancelBrowserUserAction(link)
      try checkOwner(generation)
      if updated.state == .cancelled && updated.callbackDelivered != true {
        _ = try await commands.send(
          thread: thread, text: Self.cancellationPrompt,
          clientEventID: updated.callbackIds.cancellation.clientEventId.lowercased())
      }
      return updated.state
    }
  }

  private func runOperation(
    _ body: @escaping @MainActor () async throws -> ChatBrowserUserAction.State
  ) async -> ChatBrowserUserAction.State? {
    guard isActive, !closed, operation == nil, !Task.isCancelled else { return nil }
    didRetainInteraction(self)
    update {
      $0.isWorking = true
      $0.error = nil
    }
    let generation = generation
    let task = Task<ChatBrowserUserAction.State?, Never> { @MainActor [weak self] in
      guard let self else { return nil }
      defer {
        if self.generation == generation {
          update { $0.isWorking = false }
          operation = nil
        }
      }
      do {
        let result = try await body()
        try checkOwner(generation)
        invalidate()
        let refreshed = try await read()
        try checkOwner(generation)
        await didContinue()
        guard case .action(let action) = refreshed, action.state == result else { return nil }
        return result
      } catch is CancellationError {
        return nil
      } catch {
        guard !closed, self.generation == generation, !Task.isCancelled else { return nil }
        update { $0.error = ChatRequestFailure.message(for: error) }
        didFail(error)
        invalidate()
        return nil
      }
    }
    operation = task
    let result = await task.value
    guard self.generation == generation, !Task.isCancelled else { return nil }
    return result
  }

  private func read() async throws -> ChatBrowserUserActionLookup {
    let generation = generation
    try checkOwner(generation)
    let task = try stateStore.get(lookup)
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
    update {
      $0.isWorking = false
      $0.isPreflighting = false
    }
  }

  func close() {
    closed = true
    deactivate()
    do { try stateStore.set(lifetime, false) } catch { didFail(error) }
  }

  private func value<Value>(of signal: Signal<Value>) -> Value {
    do { return try stateStore.get(signal) } catch {
      preconditionFailure("Cannot read browser input graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update browser input graph: \(error)")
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

import CCState
import ChatData
import ChatDomain
import Foundation

/// One response per input event. A recycled row and its editor share the same draft and write.
@MainActor
final class ElicitationStore {
  struct Presentation: Equatable {
    var values: [String: ChatElicitation.Input]
    var issues: [String: ChatElicitation.Issue] = [:]
    var active = false
    var submitted = false
    var working = false
    var unconfirmed = false
    var error: String?
  }

  let form: ChatElicitation
  let graph: CCState.Store
  let presentation: Computed<Presentation>
  private(set) lazy var receipt = makeReceipt()
  private let model: CCState.State<Presentation>
  private let initialValues: [String: ChatElicitation.Input]
  private let active: Computed<Bool>
  private let answered: Computed<Bool>
  private let revision = CCState.State(0)
  private let reload: Command<Void, Void>
  private let commands: ChatCommands
  private let didFail: @MainActor (Error) -> Void
  private let didContinue: @MainActor () async -> Void
  private let retain: @MainActor (ElicitationStore) -> Void
  private let release: @MainActor () -> Void
  private var readTask: Task<Bool, Error>?
  private var operation: Task<Void, Never>?
  private var closed = false

  init(
    form: ChatElicitation, commands: ChatCommands, graph: CCState.Store,
    persistedEventIDs: Computed<Set<String>>?,
    didFail: @escaping @MainActor (Error) -> Void,
    didContinue: @escaping @MainActor () async -> Void,
    retain: @escaping @MainActor (ElicitationStore) -> Void,
    release: @escaping @MainActor () -> Void
  ) {
    self.form = form
    self.commands = commands
    self.graph = graph
    self.didFail = didFail
    self.didContinue = didContinue
    self.retain = retain
    self.release = release
    initialValues = form.initialValues
    let model = CCState.State(Presentation(values: initialValues))
    self.model = model
    active = Computed { get in try get(model).active }
    let answered = Computed { get in
      if try get(model).submitted { return true }
      guard let persistedEventIDs else { return false }
      return try get(persistedEventIDs).contains(form.requestID)
    }
    self.answered = answered
    presentation = Computed { get in
      var state = try get(model)
      state.submitted = try get(answered)
      return state
    }
    let revision = revision
    reload = Command { context in try context.set(revision, update: { $0 + 1 }) }
  }

  private func makeReceipt() -> Computed<Task<Bool, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active) else { throw CancellationError() }
      let submitted = try get(answered)
      _ = try get(revision)
      let signal = options.signal
      let client = commands.approvalClient
      let task = Task<Bool, Error> { @MainActor [weak self, form] in
        if submitted { return true }
        do {
          try Task.checkCancellation()
          let result = try await client.hasSubmittedResponse(form)
          try Task.checkCancellation()
          try signal.checkCancellation()
          return result
        } catch {
          if let self, !closed, !signal.isCancelled, !Task.isCancelled { didFail(error) }
          throw error
        }
      }
      readTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  var current: Presentation {
    do { return try graph.get(presentation) } catch {
      preconditionFailure("Cannot read the form graph: \(error)")
    }
  }

  var isWorking: Bool { operation != nil }

  private var canRespond: Bool {
    let state = current
    return !closed && state.active && !state.submitted && !state.unconfirmed
  }

  func activate() {
    guard !closed else { return }
    update { $0.active = true }
  }

  func deactivate() {
    // An unmounted row can still have a cached task with no graph observer to invalidate it.
    readTask?.cancel()
    readTask = nil
    operation?.cancel()
    operation = nil
    update {
      $0.active = false
      $0.working = false
    }
    do { try graph.set(reload) } catch { didFail(error) }
  }

  func close() {
    closed = true
    deactivate()
    update {
      $0.values = [:]
      $0.issues = [:]
      $0.error = nil
    }
  }

  func edit(_ field: ChatElicitation.Field, value: ChatElicitation.Input?) {
    guard canRespond, !isWorking else { return }
    guard form.fields.contains(field) else { return }
    let initialValues = form.initialValues
    update {
      // Text fields return "" when cleared. Only an initially absent optional answer
      // can drop that edit without losing a default override or an explicit empty answer.
      let cleared = value == .string("") && !field.required && initialValues[field.id] == nil
      $0.values[field.id] = cleared ? nil : value
      if !$0.issues.isEmpty { $0.issues = form.validate($0.values).issues }
      $0.error = nil
    }
  }

  func refresh() {
    guard !closed, current.active, !isWorking else { return }
    do { try graph.set(reload) } catch { didFail(error) }
  }

  func confirmReceipt() {
    guard !closed, current.submitted || (current.active && !isWorking) else { return }
    markSubmitted()
  }

  func respond(_ action: ChatElicitation.Action, isQuestion: Bool = false) async {
    guard canRespond, !isWorking, !Task.isCancelled else { return }
    let values = current.values
    let issues = action == .accept ? form.validate(values).issues : [:]
    update {
      $0.issues = issues
      $0.error = nil
    }
    guard issues.isEmpty else { return }
    await perform { [values] store in
      let prompt = try store.form.response(action, values: values)
      let document =
        isQuestion
        ? try store.form.questionAnswer(
          action, values: values, yes: String(localized: "Yes"), no: String(localized: "No"),
          skipped: String(localized: "Skipped", table: "ElicitationFeedback"))
        : nil
      try await store.deliver(prompt, document: document)
    }
  }

  private func perform(
    _ write: @escaping @MainActor (ElicitationStore) async throws -> Void
  ) async {
    guard canRespond, operation == nil, !Task.isCancelled else { return }
    update {
      $0.working = true
      $0.error = nil
    }
    let task = Task { @MainActor [weak self] in
      guard let self, !Task.isCancelled else { return }
      defer {
        if !Task.isCancelled {
          operation = nil
          update {
            $0.working = false
          }
        }
      }
      do {
        try await write(self)
      } catch is CancellationError {
      } catch {
        guard !closed, !Task.isCancelled else { return }
        if current.unconfirmed {
          didFail(error)
          if case ChatError.sendUncertain = error {
            await reconcile()
            return
          }
        }
        update {
          $0.unconfirmed = false
          $0.error = ChatRequestFailure.message(for: error)
        }
      }
    }
    operation = task
    await task.value
  }

  private func deliver(_ prompt: String, document: ChatDraftDocument? = nil)
    async throws
  {
    let submitted = try await checkReceipt()
    guard !closed, current.active, !current.submitted, !Task.isCancelled else { return }
    if !submitted {
      update { $0.unconfirmed = true }
      _ = try await commands.send(
        threadID: form.threadID, text: prompt, document: document, clientEventID: form.requestID,
        chatThreadSortEventID: form.requestID)
      try Task.checkCancellation()
    }
    markSubmitted()
    await didContinue()
  }

  private func checkReceipt() async throws -> Bool {
    try graph.set(reload)
    let result = try await graph.get(receipt).value
    try Task.checkCancellation()
    return result
  }

  private func reconcile() async {
    do {
      let submitted = try await checkReceipt()
      guard !closed, !Task.isCancelled else { return }
      if submitted {
        markSubmitted()
        await didContinue()
      }
    } catch {
      // The receipt graph exposes the read error and leaves the write locked.
    }
  }

  private func markSubmitted() {
    update {
      $0.submitted = true
      $0.unconfirmed = false
      $0.values = [:]
    }
  }

  private func needsRetention(_ state: Presentation) -> Bool {
    if state.working || state.unconfirmed { return true }
    if state.submitted { return false }
    return state.values != initialValues
  }

  private func update(_ mutate: (inout Presentation) -> Void) {
    do {
      let previous = try graph.get(model)
      var next = previous
      mutate(&next)
      try graph.set(model, next)
      let keep = needsRetention(next)
      guard !closed, needsRetention(previous) != keep else { return }
      if keep { retain(self) } else { release() }
    } catch {
      preconditionFailure("Cannot update the form graph: \(error)")
    }
  }

  isolated deinit {
    readTask?.cancel()
    operation?.cancel()
  }
}

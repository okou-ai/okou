import CCState
import ChatData
import ChatDomain
import Foundation
import Synchronization

/// One draft's original read Task and explicit, conversation-owned mail operation.
@MainActor
final class MailDraftCardStore {
  static let rateLimitedCode = "MAIL_RATE_LIMITED"

  private enum ReadSource: Equatable, Sendable {
    case remote
    // Authoritative mutation response, not a second copy of read loading/data/error.
    case confirmed(ChatMailDraft?)
  }

  /// The explicit Send or Discard: whether it is running, whether its outcome still needs a
  /// read-only check, its failure, and how many sends the provider confirmed.
  struct Attempt: Equatable {
    var isWorking = false
    var requiresReadback = false
    var error: String?
    var sentCount = 0
    var failureStatus: Int?
    var failureCode: String?
    // A definite non-send rejection still requires a fresh read before explicit retry.
    var sendWasRejected = false
  }

  /// A confirmed decision snapshot for batch selection, never a replacement for the read Task.
  struct Review: Equatable {
    let draft: ChatMailDraft?
    let attempt: Attempt
    let isActive: Bool
    let isCurrent: Bool

    var isReady: Bool {
      guard isActive, isCurrent, !attempt.isWorking, !attempt.requiresReadback, let draft
      else { return false }
      return draft.status == .draft && draft.detailAvailable && !draft.needsReconnect
        && !(draft.to.isEmpty && draft.cc.isEmpty && draft.bcc.isEmpty)
    }
  }

  /// What the card shows besides the draft: whether its row is active, and the attempt.
  struct Presentation: Equatable {
    var isActive = false
    /// Counts activations. Each activation asks the row to load the draft again.
    var activation = 0
    var attempt = Attempt()
  }

  let id: String
  /// The workspace session Store that keeps this card's graph values.
  let stateStore: CCState.Store
  let requested: Computed<Bool>
  let presentation: Computed<Presentation>
  let review: Computed<Review>
  private let reviewedDraft = CCState.State<ChatMailDraft?>(nil)
  // A refresh preserves the reviewed row while immediately revoking send/selection admission.
  private let reviewIsCurrent = CCState.State(false)
  private let attempt = CCState.State(Attempt())
  private let activation = CCState.State(0)
  private let available = CCState.State(false)
  private let demand = CCState.State(false)
  private let revision = CCState.State(0)
  private let source = CCState.State(ReadSource.remote)
  private let request: Command<Void, Bool>
  private let setAvailability: Command<Void, Bool>
  private let confirm: Command<Void, ChatMailDraft?>
  private let client: APIClient
  private let readLimit: MailDraftReadLimit
  private let didFail: @MainActor (Error) -> Void
  private let didBeginMutation: @MainActor (MailDraftCardStore) -> Void
  private let batchReadAdmission: @MainActor () -> Bool
  // Caller-lifetime bookkeeping: legacy cards remain usable independently of the batch flag.
  private var hasStandaloneDemand = false
  private var current: Task<ChatMailDraft?, Error>?
  private var pending: UUID?
  private var operation: Task<Void, Never>?
  private var generation = UUID()
  private var closed = false
  private var refreshAfterMutation = false

  /// Activation is the read's `available` input.
  var isActive: Bool { snapshot(of: available) }
  var hasDemand: Bool { snapshot(of: requested) }
  var isWorking: Bool { snapshot(of: attempt).isWorking }
  var requiresReadback: Bool { snapshot(of: attempt).requiresReadback }
  var error: String? { snapshot(of: attempt).error }
  var sentCount: Int { snapshot(of: attempt).sentCount }
  var failureStatus: Int? { snapshot(of: attempt).failureStatus }
  var failureCode: String? { snapshot(of: attempt).failureCode }

  init(
    id: String, client: APIClient, readLimit: MailDraftReadLimit, graph: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void,
    didBeginMutation: @escaping @MainActor (MailDraftCardStore) -> Void,
    batchReadAdmission: @escaping @MainActor () -> Bool = { true }
  ) {
    self.id = id
    stateStore = graph
    self.client = client
    self.readLimit = readLimit
    self.didFail = didFail
    self.didBeginMutation = didBeginMutation
    self.batchReadAdmission = batchReadAdmission
    let available = available
    let demand = demand
    let revision = revision
    let source = source
    let attempt = attempt
    let activation = activation
    let reviewedDraft = reviewedDraft
    let reviewIsCurrent = reviewIsCurrent
    review = Computed { get in
      try Review(
        draft: get(reviewedDraft), attempt: get(attempt), isActive: get(available),
        isCurrent: get(reviewIsCurrent))
    }
    requested = Computed { get in try get(available) && get(demand) }
    presentation = Computed { get in
      let isActive = try get(available)
      let activations = try get(activation)
      let current = try get(attempt)
      return Presentation(isActive: isActive, activation: activations, attempt: current)
    }
    request = Command { context, refresh in
      guard try context.get(available) else { throw CancellationError() }
      if try !context.get(demand) { try context.set(demand, true) }
      if refresh {
        try context.set(reviewIsCurrent, false)
        try context.set(source, .remote)
        try context.set(revision, update: { $0 + 1 })
      }
    }
    setAvailability = Command { context, active in
      try context.set(available, active)
      if active {
        try context.set(activation, update: { $0 + 1 })
      } else {
        try context.set(demand, false)
        try context.set(reviewedDraft, nil)
        try context.set(reviewIsCurrent, false)
        try context.set(source, .remote)
      }
    }
    confirm = Command { context, draft in
      try context.set(reviewedDraft, draft)
      try context.set(reviewIsCurrent, true)
      try context.set(source, .confirmed(draft))
    }
  }

  lazy var value = makeValue()

  private func makeValue() -> Computed<Task<ChatMailDraft?, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, permitsRead, try get(available), try get(demand) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let source = try get(source)
      let signal = options.signal
      let id = UUID()
      pending = id
      let task = Task<ChatMailDraft?, Error> { @MainActor [self] in
        defer { if pending == id { pending = nil } }
        do {
          try Task.checkCancellation()
          let draft: ChatMailDraft?
          switch source {
          case .remote:
            try await readLimit.acquire()
            defer { readLimit.release() }
            // A waiter cancelled after being handed a slot still returns it unused.
            try Task.checkCancellation()
            draft = try await client.mailDraft(id: self.id)
          case .confirmed(let value): draft = value
          }
          try Task.checkCancellation()
          try signal.checkCancellation()
          guard isActive, !closed else { throw CancellationError() }
          try stateStore.set(reviewedDraft, draft)
          try stateStore.set(reviewIsCurrent, true)
          return draft
        } catch {
          if isActive, !closed, !Task.isCancelled, !signal.isCancelled {
            try stateStore.set(reviewedDraft, nil)
            try stateStore.set(reviewIsCurrent, false)
            didFail(error)
          }
          throw error
        }
      }
      current = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  func retainStandaloneDemand() { hasStandaloneDemand = true }

  private var permitsRead: Bool { hasStandaloneDemand || batchReadAdmission() }

  /// A cancelled row waiter detaches; only invalidation or owner retirement cancels HTTP.
  func read(refresh: Bool = false) async throws -> ChatMailDraft? {
    guard isActive, !closed, permitsRead, !Task.isCancelled else { throw CancellationError() }
    let generation = generation
    // A pending confirmed-result presentation is not an HTTP read to coalesce with.
    let replacingConfirmation = try stateStore.get(source) != .remote
    try stateStore.set(request, refresh && (pending == nil || replacingConfirmation))
    var task = try stateStore.get(value)
    while true {
      let result = await task.result
      try checkOwner(generation)
      let latest = try stateStore.get(value)
      if latest != task {
        task = latest
        continue
      }
      return try result.get()
    }
  }

  /// An authoritative invalidation/preflight cannot join a GET begun before that event.
  func readFresh() async throws -> ChatMailDraft? {
    guard isActive, !closed, permitsRead, !Task.isCancelled else { throw CancellationError() }
    // The initial mutation read is still replaceable. Freeze only once a write may be submitted.
    let canReplaceRead = !isWorking || !requiresReadback
    if canReplaceRead {
      current?.cancel()
      pending = nil
    }
    return try await read(refresh: canReplaceRead)
  }

  func invalidate() async {
    guard !isWorking || !requiresReadback else {
      refreshAfterMutation = true
      return
    }
    do {
      let draft = try await readFresh()
      guard !isWorking, case .remote = try stateStore.get(source) else { return }
      reconcileAttempt(with: draft)
    } catch {
      // The original resource Task owns the error; invalidation is never a mutation retry.
    }
  }

  func load() async {
    guard !isWorking else { return }
    do {
      let draft = try await read()
      if !isWorking, case .remote = try stateStore.get(source) {
        reconcileAttempt(with: draft)
      }
    } catch {
      // The original Task retains the failure and the native card offers explicit retry.
    }
  }

  func refresh() async {
    guard !isWorking else {
      refreshAfterMutation = true
      return
    }
    do {
      let draft = try await read(refresh: true)
      guard !isWorking, case .remote = try stateStore.get(source) else { return }
      reconcileAttempt(with: draft)
    } catch {
      // Read retry never submits Send or Discard; its original Task presents any failure.
    }
  }

  private func reconcileAttempt(with draft: ChatMailDraft?, clearError: Bool = true) {
    let rejected = snapshot(of: attempt).sendWasRejected
    // Observing an in-progress send supersedes even an earlier definite rejection.
    if rejected, draft?.status == .sending {
      update { $0.sendWasRejected = false }
      return
    }
    // A surviving draft releases only a known rejection, never an ambiguous send.
    guard !requiresReadback || rejected || draft?.status == .sent || draft?.status == .deleted
    else { return }
    update {
      $0.requiresReadback = false
      $0.sendWasRejected = false
      if clearError { $0.error = nil }
    }
  }

  func send(admission: @escaping @MainActor () -> Bool = { true }) async {
    await mutate(sending: true, admission: admission)
  }
  func discard(admission: @escaping @MainActor () -> Bool = { true }) async {
    await mutate(sending: false, admission: admission)
  }

  private func mutate(sending: Bool, admission: @escaping @MainActor () -> Bool) async {
    guard isActive, !closed, operation == nil, !requiresReadback, !Task.isCancelled, admission()
    else { return }
    update {
      $0.isWorking = true
      $0.error = nil
      $0.failureStatus = nil
      $0.failureCode = nil
      $0.sendWasRejected = false
    }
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
        let draft = try await read()
        try checkOwner(generation)
        guard let draft, draft.status == .draft, draft.detailAvailable else {
          throw ChatError.invalidContract("This draft is no longer available.")
        }
        if sending
          && (draft.needsReconnect || (draft.to.isEmpty && draft.cc.isEmpty && draft.bcc.isEmpty))
        {
          throw ChatError.invalidContract("Reconnect your mail account and check the recipients.")
        }
        // A batch may have been dismissed or disabled while this per-ID read was suspended.
        guard admission() else { throw CancellationError() }
        didBeginMutation(self)
        // Freeze the reviewed baseline while the explicit write owns the transition.
        // A late read cannot replace either this baseline or the confirmed response.
        current?.cancel()
        pending = nil
        try stateStore.set(confirm, draft)
        update { $0.requiresReadback = true }
        if sending {
          let result = try await client.sendMailDraft(id: id)
          try checkOwner(generation)
          current?.cancel()
          pending = nil
          try stateStore.set(confirm, result)
          update {
            $0.requiresReadback = result.status != .sent && result.status != .deleted
            if result.status == .sent { $0.sentCount += 1 }
          }
        } else {
          try await client.discardMailDraft(id: id)
          try checkOwner(generation)
          try await readbackAfterMutation()
          try checkOwner(generation)
          update { $0.requiresReadback = false }
        }
      } catch is CancellationError {
      } catch {
        guard !closed, isActive, self.generation == generation, !Task.isCancelled else { return }
        let apiError = error as? APIClientError
        let status = apiError?.statusCode
        let code = apiError?.serverCode
        let isSendRateLimited =
          sending && code == Self.rateLimitedCode && (status == 400 || status == 429)
        let message: String
        if isSendRateLimited {
          message = ChatRequestFailure.message(for: error)
        } else if let failure = apiError, sending, failure.statusCode == 400 {
          message = String(
            localized: "The mail provider rejected this email. Check the recipients.")
        } else if let failure = apiError, sending, failure.statusCode == 409 {
          message = String(localized: "This draft can no longer be sent.")
        } else {
          message = ChatRequestFailure.message(for: error)
        }
        update {
          $0.error = message
          $0.failureStatus = status
          $0.failureCode = code
          if isSendRateLimited {
            // Confirmed not accepted by the provider; keep the draft ready for explicit retry
            // without triggering a GET readback storm while rate-limited.
            $0.requiresReadback = false
            $0.sendWasRejected = false
          } else {
            $0.sendWasRejected = sending && [400, 401, 403, 404, 426].contains(status ?? 0)
          }
        }
        didFail(error)
        // Known provider rejection reconciles with a read, never another write.
        if !isSendRateLimited, let failure = apiError, sending,
          failure.statusCode == 400 || failure.statusCode == 409
        {
          do {
            try await readbackAfterMutation()
            try checkOwner(generation)
            let reconciled = try await read()
            reconcileAttempt(with: reconciled, clearError: false)
          } catch {}
        }
      }
      await drainInvalidations(generation: generation)
    }
    operation = task
    await task.value
  }

  private func drainInvalidations(generation: UUID) async {
    // The per-ID operation owns this drain, not its possibly dismissed/cancelled batch waiter.
    while refreshAfterMutation, !closed, isActive, self.generation == generation,
      !Task.isCancelled
    {
      refreshAfterMutation = false
      do {
        try await readbackAfterMutation()
        try checkOwner(generation)
        let draft = try await read()
        try checkOwner(generation)
        reconcileAttempt(with: draft)
      } catch {
        // The original read Task presents the error; only another invalidation starts a new read.
      }
    }
  }

  private func readbackAfterMutation() async throws {
    // Readback must start after the write response, not reuse an older in-flight GET.
    current?.cancel()
    pending = nil
    _ = try await read(refresh: true)
  }

  private func checkOwner(_ generation: UUID) throws {
    try Task.checkCancellation()
    guard isActive, !closed, self.generation == generation else { throw CancellationError() }
  }

  func activate() {
    guard !isActive, !closed else { return }
    do { try stateStore.set(setAvailability, true) } catch { didFail(error) }
  }

  func deactivate() {
    refreshAfterMutation = false
    generation = UUID()
    current?.cancel()
    current = nil
    pending = nil
    operation?.cancel()
    operation = nil
    update { $0.isWorking = false }
    do { try stateStore.set(setAvailability, false) } catch { didFail(error) }
  }

  func close() {
    closed = true
    deactivate()
    update { $0.error = nil }
  }

  // The card's own states are synchronous in-process values; reads and writes cannot fail.
  private func snapshot<Value>(of signal: Signal<Value>) -> Value {
    do { return try stateStore.get(signal) } catch {
      preconditionFailure("Cannot read the mail draft card graph: \(error)")
    }
  }

  private func update(_ mutation: (inout Attempt) -> Void) {
    var next = snapshot(of: attempt)
    mutation(&next)
    do { try stateStore.set(attempt, next) } catch {
      preconditionFailure("Cannot update the mail draft card graph: \(error)")
    }
  }

  isolated deinit {
    current?.cancel()
    operation?.cancel()
  }
}

/// The concurrent mail draft reads of one conversation. Its cards share this budget, as on Web,
/// because Gmail rejects a mailbox's excess concurrent requests with HTTP 429.
final class MailDraftReadLimit: Sendable {
  private struct Waiter: Sendable {
    let id: UUID
    let continuation: CheckedContinuation<Void, Error>
  }

  private struct State {
    var reading = 0
    var waiters: [Waiter] = []
  }

  private let maxConcurrent: Int
  private let state = Mutex(State())

  init(maxConcurrent: Int) {
    self.maxConcurrent = maxConcurrent
  }

  /// Waits in arrival order for a read slot. A cancelled waiter leaves without taking one.
  func acquire() async throws {
    let id = UUID()
    try await withTaskCancellationHandler {
      try Task.checkCancellation()
      try await withCheckedThrowingContinuation { continuation in
        admit(id, continuation)
      }
    } onCancel: {
      leave(id)
    }
  }

  /// Hands the slot to the longest waiter, or frees it.
  func release() {
    let next = state.withLock { state -> Waiter? in
      guard !state.waiters.isEmpty else {
        state.reading -= 1
        return nil
      }
      return state.waiters.removeFirst()
    }
    next?.continuation.resume()
  }

  private func admit(_ id: UUID, _ continuation: CheckedContinuation<Void, Error>) {
    let admitted = state.withLock { state -> Result<Void, Error>? in
      // The flag is set before `leave` runs, so a cancelled waiter is either refused here or
      // found in the queue by `leave`.
      if Task.isCancelled { return .failure(CancellationError()) }
      guard state.reading < maxConcurrent else {
        state.waiters.append(Waiter(id: id, continuation: continuation))
        return nil
      }
      state.reading += 1
      return .success(())
    }
    // No continuation resumes while the state lock is held.
    if let admitted { continuation.resume(with: admitted) }
  }

  private func leave(_ id: UUID) {
    let waiter = state.withLock { state -> Waiter? in
      guard let index = state.waiters.firstIndex(where: { $0.id == id }) else { return nil }
      return state.waiters.remove(at: index)
    }
    waiter?.continuation.resume(throwing: CancellationError())
  }
}

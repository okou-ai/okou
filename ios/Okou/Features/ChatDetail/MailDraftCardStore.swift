import CCState
import ChatData
import ChatDomain
import Foundation

/// One draft's original read Task and explicit, conversation-owned mail operation.
@MainActor
final class MailDraftCardStore {
  nonisolated static let rateLimitedCode = "MAIL_RATE_LIMITED"
  typealias Attempt = MailDraftAttempt
  typealias Review = MailDraftReview
  typealias Presentation = MailDraftPresentation

  private enum ReadSource: Equatable, Sendable {
    case remote
    // Authoritative mutation response, not a second copy of read loading/data/error.
    case confirmed(ChatMailDraft?)
  }

  let id: String
  /// The workspace session Store that keeps this card's graph values.
  let stateStore: CCState.Store
  let requested: Computed<Bool>
  let presentation: Computed<Presentation>
  let review: Computed<Review>
  private let reviewState = CCState.State(MailDraftReviewSnapshot())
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
  private var batchOperationActive = false
  let gmailReviewEnabled: Computed<Bool>
  private var reviewedSend: GmailReviewedSend?
  var reviewsGmail: Bool { snapshot(of: gmailReviewEnabled) }
  private var current: Task<ChatMailDraft?, Error>?
  private var pending: UUID?
  private var operation: Task<Void, Never>?
  private var generation = UUID()
  private var closed = false
  private var refreshAfterMutation = false

  /// Activation is the read's `available` input.
  var isActive: Bool { snapshot(of: available) }
  var hasDemand: Bool { snapshot(of: requested) }
  var hasReview: Bool {
    let state = snapshot(of: reviewState)
    return state.summary != nil || state.draft != nil
  }
  var isWorking: Bool { snapshot(of: attempt).isWorking }
  var requiresReadback: Bool { snapshot(of: attempt).requiresReadback }
  var error: MailDraftFailure? { snapshot(of: attempt).error }
  var sentCount: Int { snapshot(of: attempt).sentCount }

  init(
    id: String, client: APIClient, readLimit: MailDraftReadLimit, graph: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void,
    didBeginMutation: @escaping @MainActor (MailDraftCardStore) -> Void,
    gmailReviewEnabled: Computed<Bool>
  ) {
    self.id = id
    stateStore = graph
    self.client = client
    self.readLimit = readLimit
    self.didFail = didFail
    self.didBeginMutation = didBeginMutation
    self.gmailReviewEnabled = gmailReviewEnabled
    let available = available
    let demand = demand
    let revision = revision
    let source = source
    let attempt = attempt
    let activation = activation
    let reviewState = reviewState
    review = Computed { get in
      let current = try get(reviewState)
      return Review(
        draft: current.draft, summary: current.summary, attempt: try get(attempt),
        isActive: try get(available), isCurrent: current.isCurrent,
        reviewFailed: current.loadFailed, reviewUnavailable: current.isUnavailable)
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
        try context.set(
          reviewState,
          update: { state in
            var next = state
            next.isCurrent = false
            next.loadFailed = false
            return next
          })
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
        try context.set(reviewState, MailDraftReviewSnapshot())
        try context.set(source, .remote)
      }
    }
    confirm = Command { context, draft in
      try context.set(reviewState, .confirmed(draft))
      try context.set(source, .confirmed(draft))
    }
  }

  lazy var value = makeValue()

  private func makeValue() -> Computed<Task<ChatMailDraft?, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(available), try get(demand) else {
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
          try stateStore.set(reviewState, .confirmed(draft))
          return draft
        } catch {
          if isActive, !closed, !Task.isCancelled, !signal.isCancelled {
            var failed = snapshot(of: reviewState)
            failed.draft = nil
            failed.isCurrent = false
            failed.loadFailed = true
            try stateStore.set(reviewState, failed)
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

  /// A cancelled row waiter detaches; only invalidation or owner retirement cancels HTTP.
  func read(refresh: Bool = false) async throws -> ChatMailDraft? {
    guard isActive, !closed, !Task.isCancelled else { throw CancellationError() }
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
    guard isActive, !closed, !Task.isCancelled else { throw CancellationError() }
    // The initial mutation read is still replaceable. Freeze only once a write may be submitted.
    let canReplaceRead = !isWorking || !requiresReadback
    if canReplaceRead {
      current?.cancel()
      pending = nil
    }
    return try await read(refresh: canReplaceRead)
  }

  func invalidate() async {
    if let reviewedSend, requiresReadback {
      reviewedSend.invalidate()
      return
    }
    guard !isWorking || !requiresReadback else {
      refreshAfterMutation = true
      return
    }
    do {
      let draft = try await readFresh()
      guard !isWorking, case .remote = try stateStore.get(source) else { return }
      reconcileAttempt(withStatus: draft?.status)
    } catch {
      // The original resource Task owns the error; invalidation is never a mutation retry.
    }
  }

  func load() async {
    guard !isWorking else { return }
    do {
      let draft = try await read()
      if !isWorking, case .remote = try stateStore.get(source) {
        reconcileAttempt(withStatus: draft?.status)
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
      reconcileAttempt(withStatus: draft?.status)
    } catch {
      // Read retry never submits Send or Discard; its original Task presents any failure.
    }
  }

  private func reconcileAttempt(
    withStatus status: ChatMailDraft.Status?, clearError: Bool = true
  ) {
    let canRetry = snapshot(of: attempt).canRetryAfterRead
    // Observing an in-progress send supersedes an earlier confirmed non-send.
    if canRetry, status == .sending {
      update { $0.canRetryAfterRead = false }
      return
    }
    // A surviving draft releases only a known non-send, never an ambiguous send.
    guard
      !requiresReadback || canRetry || status == .sent || status == .queued || status == .deleted
    else { return }
    update {
      $0.requiresReadback = false
      $0.canRetryAfterRead = false
      if clearError { $0.error = nil }
    }
  }

  func beginReviewRefresh() {
    guard isActive, !closed, !isWorking, !batchOperationActive else { return }
    updateReview {
      $0.isCurrent = false
      $0.loadFailed = false
    }
  }

  func applyStreamedReview(_ item: ChatMailReviewItem) {
    guard isActive, !closed, !isWorking, !batchOperationActive else { return }
    let preservesTerminal: Bool
    if case .confirmed(let confirmed) = snapshot(of: source),
      confirmed == nil || confirmed?.status == .sent || confirmed?.status == .deleted
    {
      preservesTerminal = true
    } else {
      preservesTerminal = false
    }
    var next = snapshot(of: reviewState)
    let outcome = next.apply(item, preservesTerminalWrite: preservesTerminal)
    if outcome.resetRemoteSource { writeState(source, .remote) }
    writeState(reviewState, next)
    if let status = outcome.reconcileStatus { reconcileAttempt(withStatus: status) }
  }

  func markStreamedReviewFailed() {
    guard isActive, !closed, !isWorking, !batchOperationActive, !snapshot(of: reviewState).isCurrent
    else { return }
    updateReview { $0.loadFailed = true }
  }

  func beginBatchSend() -> Bool {
    guard isActive, !closed, operation == nil, !batchOperationActive, !isWorking,
      !requiresReadback, snapshot(of: review).isReady
    else { return false }
    batchOperationActive = true
    current?.cancel()
    pending = nil
    didBeginMutation(self)
    update {
      $0.isWorking = true
      $0.error = nil
      $0.canRetryAfterRead = false
      $0.requiresReadback = true
    }
    return true
  }

  func applyBatchSendItem(_ item: ChatMailDraftBatchSendItem) {
    batchOperationActive = false
    let transition = MailDraftBatchItemTransition(item)
    if let status = transition.confirmedStatus {
      confirmBatchStatus(status, draft: item.mailDraft)
    }
    update {
      $0.isWorking = false
      $0.requiresReadback = transition.requiresReadback
      $0.canRetryAfterRead = false
      $0.error = transition.error.map(MailDraftFailure.inline)
      if transition.incrementSent { $0.sentCount += 1 }
    }
  }

  func applyBatchSendRejection(message: String) {
    batchOperationActive = false
    update {
      $0.isWorking = false
      $0.requiresReadback = false
      $0.canRetryAfterRead = false
      $0.error = .inline(message)
    }
  }

  func markBatchSendInterrupted(message: String? = nil) {
    batchOperationActive = false
    update {
      $0.isWorking = false
      $0.requiresReadback = true
      $0.canRetryAfterRead = false
      if let message { $0.error = .inline(message) }
    }
  }

  private func confirmBatchStatus(_ status: ChatMailDraft.Status, draft: ChatMailDraft?) {
    if let draft {
      do { try stateStore.set(confirm, draft) } catch { didFail(error) }
      return
    }
    let current = snapshot(of: reviewState)
    if let existing = current.draft {
      do { try stateStore.set(confirm, existing.withStatus(status)) } catch { didFail(error) }
      return
    }
    if let summary = current.summary {
      updateReview {
        $0.summary = summary.withStatus(status)
        $0.isUnavailable = status == .deleted
        $0.isCurrent = true
      }
    }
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
        reconcileAttempt(withStatus: draft?.status)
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
    if reviewedSend?.awaitingApproval == true {
      update { $0.requiresReadback = false }
    }
    reviewedSend?.dismiss()
    reviewedSend = nil
    refreshAfterMutation = false
    batchOperationActive = false
    generation = UUID()
    current?.cancel()
    current = nil
    pending = nil
    operation?.cancel()
    operation = nil
    update {
      $0.isWorking = false
      $0.isReviewingGmail = false
      $0.gmailReview = nil
    }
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

  private func writeState<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update the mail draft card graph: \(error)")
    }
  }

  private func updateReview(_ mutation: (inout MailDraftReviewSnapshot) -> Void) {
    var next = snapshot(of: reviewState)
    mutation(&next)
    writeState(reviewState, next)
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

extension MailDraftCardStore {
  func send(
    reviewed: MailSendTarget? = nil, batchID: String? = nil,
    onFailure: (@MainActor (Error) -> Void)? = nil,
    admission: @escaping @MainActor () -> Bool = { true }
  ) async {
    let current = snapshot(of: review)
    let target =
      reviewed
      ?? current.effectiveSummary.map {
        MailSendTarget(id: id, summary: $0, draft: current.draft)
      }
    await mutate(
      action: .send, admission: admission, onFailure: onFailure, target: target, batchID: batchID)
  }
  func discard(
    reviewed: MailSendTarget? = nil, batchID: String? = nil,
    admission: @escaping @MainActor () -> Bool = { true }
  ) async {
    let current = snapshot(of: review)
    let target =
      reviewed
      ?? current.effectiveSummary.map {
        MailSendTarget(id: id, summary: $0, draft: current.draft)
      }
    await mutate(action: .trash, admission: admission, target: target, batchID: batchID)
  }

  func requestRead(_ draft: ChatMailDraft, batchID: String? = nil) async {
    guard draft.provider == "gmail", draft.gmailReview == .approval else { return }
    let target = MailSendTarget(id: id, summary: ChatMailReviewDraft(draft: draft), draft: draft)
    await mutate(action: .read, admission: { true }, target: target, batchID: batchID)
  }

  private func mutate(
    action: ChatGmailAction, admission: @escaping @MainActor () -> Bool,
    onFailure: (@MainActor (Error) -> Void)? = nil,
    target: MailSendTarget? = nil, batchID: String? = nil
  ) async {
    guard isActive, !closed, operation == nil, !batchOperationActive, !requiresReadback,
      !Task.isCancelled, admission()
    else { return }
    update {
      $0.isWorking = true
      $0.error = nil
      $0.canRetryAfterRead = false
    }
    let generation = generation
    let sending = action == .send
    let useReview =
      (target?.summary.provider ?? "gmail") == "gmail"
      && (reviewsGmail || (!sending && target?.summary.gmailReview != nil))
    let gmail = useReview ? GmailReviewedSend(batchID: batchID, action: action) : nil
    reviewedSend = gmail
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      defer {
        if self.generation == generation {
          reviewedSend = nil
          update {
            $0.isWorking = false
            $0.isReviewingGmail = false
            $0.gmailReview = nil
          }
          operation = nil
        }
      }
      do {
        let refresh =
          (gmail != nil || (sending && batchID != nil)) && target?.draft?.gmailReview == nil
        let draft = try await (refresh ? readFresh() : read())
        guard !Task.isCancelled, isActive, !closed, self.generation == generation else { return }
        guard
          let draft = try validated(
            draft, for: target, action: action,
            reviewed: gmail != nil || (sending && batchID != nil))
        else { return }
        guard gmail?.dismissed != true else { return }
        // A batch may have been dismissed while this per-ID read was suspended.
        guard admission() else { throw CancellationError() }
        if action != .read { didBeginMutation(self) }
        // Freeze the reviewed baseline while the explicit write owns the transition.
        // A late read cannot replace either this baseline or the confirmed response.
        current?.cancel()
        pending = nil
        try stateStore.set(confirm, draft)
        update {
          $0.isReviewingGmail = gmail != nil
          $0.requiresReadback = action != .read
        }
        if sending || gmail != nil {
          try await submit(draft, gmail: gmail, generation: generation, admission: admission)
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
        // A batch must revoke sibling sends before this failure is presented or read back.
        onFailure?(error)
        let failure = MailDraftMutationFailure(
          error: error, sending: sending, reviewedGmail: gmail != nil)
        let checkingApproval = gmail?.awaitingApproval == true
        let reviewedSendFailed = gmail?.action == .send && requiresReadback && !checkingApproval
        update {
          let message = checkingApproval ? ChatRequestFailure.message(for: error) : failure.message
          $0.error =
            reviewedSendFailed
            ? .reviewedSend(MailSendNotice(batchID: batchID, message: message)) : .inline(message)
          if failure.isRateLimited || action == .read {
            // Confirmed not accepted by the provider; keep the draft ready for explicit retry
            // without triggering a GET readback storm while rate-limited.
            $0.requiresReadback = false
            $0.canRetryAfterRead = false
          } else {
            $0.canRetryAfterRead =
              checkingApproval || failure.sendWasRejected
              || (action == .trash && (error as? APIClientError)?.statusCode == 400)
          }
        }
        didFail(error)
        // Reconcile uncertain sends with a read. Avoid repeating a failed preflight GET.
        let reconcile =
          gmail == nil ? failure.shouldReconcileRead : requiresReadback && !failure.isRateLimited
        if reconcile {
          do {
            try await readbackAfterMutation()
            try checkOwner(generation)
            let reconciled = try await read()
            try checkOwner(generation)
            reconcileAttempt(withStatus: reconciled?.status, clearError: false)
          } catch {}
        }
      }
      await drainInvalidations(generation: generation)
    }
    operation = task
    await task.value
  }

  func choose(_ choice: ChatElicitation.Option, for prompt: GmailSendReview) {
    guard let reviewedSend, snapshot(of: attempt).gmailReview == prompt,
      prompt.submitting == nil, let answer = prompt.approval.answer(choice)
    else { return }
    guard reviewsGmail || (reviewedSend.action != .send && prompt.draft.gmailReview != nil) else {
      reviewedSend.dismiss()
      return
    }
    if reviewedSend.choose(answer) {
      update { $0.gmailReview?.submitting = choice }
    }
  }

  func dismissGmailReview(batchID: String? = nil) {
    guard let reviewedSend, reviewedSend.batchID == batchID else { return }
    reviewedSend.dismiss()
  }

  private func validated(
    _ draft: ChatMailDraft?, for target: MailSendTarget?, action: ChatGmailAction, reviewed: Bool
  ) throws -> ChatMailDraft? {
    if action == .read {
      guard let draft, reviewed, draft.gmailReview == .approval, target?.matches(draft) == true
      else { return nil }
      return draft
    }
    guard let draft, draft.status == .draft, draft.detailAvailable else {
      throw ChatError.invalidContract("This draft is no longer available.")
    }
    if action == .trash {
      guard draft.provider == "gmail" && (reviewed || draft.gmailReview != nil) else {
        return draft
      }
      guard reviewedSend != nil, target?.id == id, target?.matches(draft) == true else {
        update {
          $0.error = .inline(
            String(localized: "This draft changed. Review it again.", table: "MailBatch"))
        }
        return nil
      }
      return draft
    }
    if draft.needsReconnect || (draft.to.isEmpty && draft.cc.isEmpty && draft.bcc.isEmpty) {
      throw ChatError.invalidContract("Reconnect your mail account and check the recipients.")
    }
    guard reviewed else { return draft }
    guard reviewsGmail, target?.matches(draft) == true, target?.id == id,
      draft.provider != "gmail" || (reviewedSend != nil && draft.gmailMessageId?.isEmpty == false)
    else {
      update {
        $0.error = .inline(String(localized: "This draft changed. Review it before sending."))
      }
      return nil
    }
    return draft
  }

  private func submit(
    _ draft: ChatMailDraft, gmail: GmailReviewedSend?, generation: UUID,
    admission: @MainActor () -> Bool
  ) async throws {
    let result: ChatMailDraft
    if let gmail {
      let response = try await gmail.perform(
        id: id, draft: draft, client: client,
        admitted: {
          (self.reviewsGmail || (gmail.action != .send && draft.gmailReview != nil)) && admission()
        },
        present: { review in self.update { $0.gmailReview = review } })
      try checkOwner(generation)
      switch response {
      case .declined:
        update { $0.requiresReadback = false }
        return
      case .changed(let latest):
        try stateStore.set(confirm, latest)
        update {
          $0.requiresReadback = latest?.status == .sending
          $0.error = .inline(
            String(localized: "This draft changed. Review it again.", table: "MailBatch"))
        }
        return
      case .updated(let updated):
        result = updated
      }
    } else {
      result = try await client.sendMailDraft(id: id)
      try checkOwner(generation)
    }
    current?.cancel()
    pending = nil
    try stateStore.set(confirm, result)
    update {
      $0.requiresReadback =
        gmail?.action != .read && result.status != .sent && result.status != .queued
        && result.status != .deleted
      if gmail?.action != .read && result.status == .sent { $0.sentCount += 1 }
    }
  }
}

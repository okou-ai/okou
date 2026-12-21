import CCState
import ChatData
import Foundation
import Synchronization

/// The stored batch a review link names: its title, members, and their recorded statuses. Each
/// activation reads it again. It never reads a member draft, so a batch card costs one request
/// however many emails it holds.
@MainActor
final class MailDraftBatchLinkStore {
  struct Presentation: Equatable {
    var isActive = false
  }

  let action: ChatMailDraftBatchAction
  let stateStore: CCState.Store
  let presentation: Computed<Presentation>
  private let active = CCState.State(false)
  private let revision = CCState.State(0)
  private let lifetime = CCState.State(true)
  private let reload: Command<Void, Void>
  private let client: APIClient
  private let didFail: @MainActor (Error) -> Void
  private var readTask: Task<ChatMailDraftBatch?, Error>?
  // Members are fixed when the batch is stored; a read records them to scope invalidations.
  private var memberIDs: Set<String> = []
  private var closed = false

  var isActive: Bool { value(of: active) }

  init(
    action: ChatMailDraftBatchAction, client: APIClient, graph: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.action = action
    self.client = client
    stateStore = graph
    self.didFail = didFail
    let revision = revision
    reload = Command { context in try context.set(revision, update: { $0 + 1 }) }
    let active = active
    presentation = Computed { get in Presentation(isActive: try get(active)) }
  }

  lazy var batch = makeBatch()

  private func makeBatch() -> Computed<Task<ChatMailDraftBatch?, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(active), try get(lifetime) else {
        throw CancellationError()
      }
      _ = try get(revision)
      let signal = options.signal
      let client = client
      let id = action.batchID
      let task = Task<ChatMailDraftBatch?, Error> { @MainActor [weak self] in
        do {
          try Task.checkCancellation()
          let value = try await client.mailDraftBatch(id: id)
          try Task.checkCancellation()
          try signal.checkCancellation()
          if let self, let value { memberIDs = Set(value.drafts.map(\.mailDraftId)) }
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

  /// Retries a failed read, or reads the members' statuses again after Okou records a change.
  func refresh() {
    guard !closed else { return }
    readTask?.cancel()
    do { try stateStore.set(reload) } catch { didFail(error) }
  }

  /// A mail notification names drafts; only a batch holding one of them reads again.
  func invalidate(ids: Set<String>?) {
    guard ids.map({ !memberIDs.isDisjoint(with: $0) }) ?? true else { return }
    refresh()
  }

  func deactivate() {
    write(active, false)
    readTask?.cancel()
    readTask = nil
  }

  func close() {
    closed = true
    deactivate()
    do { try stateStore.set(lifetime, false) } catch { didFail(error) }
  }

  private func value<Value>(of signal: Signal<Value>) -> Value {
    do { return try stateStore.get(signal) } catch {
      preconditionFailure("Cannot read the mail batch link graph: \(error)")
    }
  }

  private func write<Value>(_ state: CCState.State<Value>, _ value: Value) {
    do { try stateStore.set(state, value) } catch {
      preconditionFailure("Cannot update the mail batch link graph: \(error)")
    }
  }

  isolated deinit { readTask?.cancel() }
}

/// Conversation-owned batch review stream and server-side batch send owner.
/// Selection and expansion belong to the sheet; only a confirmed ID snapshot enters this owner.
@MainActor
final class MailDraftBatchStore {
  struct Item: Equatable, Identifiable {
    let id: String
    let draft: ChatMailDraft?
    let summary: ChatMailReviewDraft?
    let attempt: MailDraftCardStore.Attempt
    let isReady: Bool
    let isDiscardable: Bool
    let reviewFailed: Bool
    let reviewUnavailable: Bool

    var sendTarget: MailSendTarget? {
      guard isReady, let summary else { return nil }
      return MailSendTarget(id: id, summary: summary, draft: draft)
    }
  }

  let action: ChatMailDraftBatchAction
  let title: String
  let cards: [MailDraftCardStore]
  let stateStore: CCState.Store
  let items: Computed<[Item]>
  let workingValue: Computed<Bool>
  let reviewLoadingValue: Computed<Bool>
  let resultValue: Computed<MailDraftBatchResult?>
  let activationValue: Computed<[Int]>
  private let working = CCState.State(false)
  private let reviewLoading = CCState.State(false)
  private let result = CCState.State<MailDraftBatchResult?>(nil)
  private let client: APIClient
  private let enabled: Computed<Bool>
  private let didFail: @MainActor (Error) -> Void
  private let didBeginOperation: @MainActor (MailDraftBatchStore) -> Void
  private let didEndOperation: @MainActor () -> Void
  private let didChangeBatch: @MainActor () -> Void
  private let cardByID: [String: MailDraftCardStore]
  private var reviewTask: Task<Void, Never>?
  private var reviewStreamID: UUID?
  private var operation: Task<Void, Never>?
  private var operationID: UUID?
  private enum ReviewState { case idle, running, dismissed }
  private var reviewState = ReviewState.idle
  private var checkpoint: (ids: Set<String>, expires: ContinuousClock.Instant)?
  private var active = false
  private var closed = false

  var isWorking: Bool { snapshot(workingValue) }
  var isReviewLoading: Bool { snapshot(reviewLoadingValue) }
  var lastResult: MailDraftBatchResult? { snapshot(resultValue) }
  var readyIDs: [String] { snapshot(items).filter(\.isReady).map(\.id) }

  init(
    action: ChatMailDraftBatchAction, title: String, cards: [MailDraftCardStore],
    client: APIClient, graph: CCState.Store, enabled: Computed<Bool>,
    didFail: @escaping @MainActor (Error) -> Void,
    didBeginOperation: @escaping @MainActor (MailDraftBatchStore) -> Void,
    didEndOperation: @escaping @MainActor () -> Void,
    didChangeBatch: @escaping @MainActor () -> Void = {}
  ) {
    self.action = action
    self.title = title
    self.cards = cards
    self.client = client
    stateStore = graph
    self.enabled = enabled
    self.didFail = didFail
    self.didBeginOperation = didBeginOperation
    self.didEndOperation = didEndOperation
    self.didChangeBatch = didChangeBatch
    cardByID = Dictionary(uniqueKeysWithValues: cards.map { ($0.id, $0) })
    let working = working
    workingValue = Computed { try $0(working) }
    let reviewLoading = reviewLoading
    reviewLoadingValue = Computed { try $0(reviewLoading) }
    let result = result
    resultValue = Computed { try $0(result) }
    activationValue = Computed { get in
      try cards.map { card in
        let presentation = try get(card.presentation)
        return presentation.isActive ? presentation.activation : 0
      }
    }
    items = Computed { get in
      try cards.map { card in
        let review = try get(card.review)
        return Item(
          id: card.id, draft: review.draft, summary: review.effectiveSummary,
          attempt: review.attempt, isReady: review.isReady, isDiscardable: review.isDiscardable,
          reviewFailed: review.reviewFailed, reviewUnavailable: review.reviewUnavailable)
      }
    }
  }

  func load() async {
    let needsReview = cards.contains { card in
      let review = snapshot(card.review)
      return !review.isCurrent && !review.reviewUnavailable
    }
    guard needsReview else { return }
    await streamReview(refreshAll: false)
  }

  func refresh() async {
    await streamReview(refreshAll: true)
  }

  private func streamReview(refreshAll: Bool) async {
    guard active, !closed, snapshot(enabled), !Task.isCancelled else { return }
    reviewTask?.cancel()
    reviewTask = nil
    if refreshAll {
      for card in cards { card.beginReviewRefresh() }
    }
    let streamID = UUID()
    reviewStreamID = streamID
    setReviewLoading(true)
    let delivered = Mutex(Set<String>())
    let batchID = action.batchID
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      defer {
        if self.reviewStreamID == streamID {
          self.reviewStreamID = nil
          self.reviewTask = nil
          self.setReviewLoading(false)
        }
      }
      do {
        try await client.reviewMailDraftBatch(id: batchID) { [weak self] item in
          try Task.checkCancellation()
          let id = item.mailDraftId.lowercased()
          delivered.withLock { _ = $0.insert(id) }
          await MainActor.run { [weak self] in
            guard let self, self.active, !self.closed, self.reviewStreamID == streamID,
              self.snapshot(self.enabled), !Task.isCancelled
            else { return }
            self.cardByID[id]?.applyStreamedReview(item)
          }
        }
        guard active, !closed, self.reviewStreamID == streamID, !Task.isCancelled else { return }
        let received = delivered.withLock { $0 }
        for card in cards where !received.contains(card.id) {
          card.markStreamedReviewFailed()
        }
      } catch is CancellationError {
      } catch {
        guard active, !closed, self.reviewStreamID == streamID, !Task.isCancelled else { return }
        let received = delivered.withLock { $0 }
        for card in cards where !received.contains(card.id) {
          card.markStreamedReviewFailed()
        }
        didFail(error)
      }
    }
    reviewTask = task
    await task.value
  }

  func loadDetails(id: String) async {
    guard active, !closed, snapshot(enabled), !Task.isCancelled,
      let card = cardByID[id.lowercased()]
    else { return }
    await card.load()
  }

  func refresh(id: String) async {
    guard active, !closed, snapshot(enabled), !Task.isCancelled,
      let card = cardByID[id.lowercased()]
    else { return }
    await card.refresh()
  }

  func discard(id: String) async {
    guard active, !closed, operation == nil, snapshot(enabled), !Task.isCancelled,
      let card = cardByID[id.lowercased()]
    else { return }
    setResult(nil)
    await card.discard { [weak self] in
      guard let self else { return false }
      return active && !closed && snapshot(enabled)
    }
    guard active, !closed, !Task.isCancelled else { return }
    didChangeBatch()
  }

  func clearResult() {
    setResult(nil)
  }

  private static func isConfirmedBatchRejection(_ error: Error) -> Bool {
    guard let failure = error as? APIClientError, let status = failure.statusCode else {
      return false
    }
    return [400, 401, 403, 409, 426].contains(status)
  }

  func send(ids: [String]) async {
    let requested = Set(ids.map { $0.lowercased() })
    await send(
      confirmed: snapshot(items).filter { requested.contains($0.id) }.compactMap(\.sendTarget))
  }

  func send(confirmed: [MailSendTarget]) async {
    guard active, !closed, operation == nil, snapshot(enabled), !Task.isCancelled else { return }
    let ready = Set(readyIDs)
    let selected = confirmed.filter { ready.contains($0.id) }
    guard !selected.isEmpty else { return }
    if cards.first?.reviewsGmail == true,
      confirmed.contains(where: { $0.summary.provider == "gmail" })
    {
      await startReviewedBatch(selected)
      return
    }
    let selectedCards = selected.compactMap { cardByID[$0.id] }
    var counters = MailDraftBatchResult()
    let activeCards = selectedCards.filter { card in
      if card.beginBatchSend() { return true }
      counters.skipped += 1
      return false
    }
    if activeCards.isEmpty {
      setResult(counters)
      return
    }
    setResult(nil)
    let operationID = UUID()
    self.operationID = operationID
    setWorking(true)
    didBeginOperation(self)
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      defer {
        setWorking(false)
        operation = nil
        self.operationID = nil
        didEndOperation()
      }
      await performServerBatchSend(
        activeCards: activeCards, initialCounters: counters, operationID: operationID)
    }
    operation = task
    await task.value
  }

  private func performServerBatchSend(
    activeCards: [MailDraftCardStore], initialCounters: MailDraftBatchResult, operationID: UUID
  ) async {
    var counters = initialCounters
    do {
      let results = try await client.sendMailDrafts(ids: activeCards.map(\.id))
      guard active, !closed, self.operationID == operationID, !Task.isCancelled else {
        for card in activeCards { card.markBatchSendInterrupted() }
        return
      }
      let byID = Dictionary(
        results.map { ($0.mailDraftId.lowercased(), $0) }, uniquingKeysWith: { first, _ in first })
      var stoppedByRateLimit = false
      for card in activeCards {
        let item =
          byID[card.id]
          ?? ChatMailDraftBatchSendItem(
            mailDraftId: card.id, outcome: .skipped, mailDraft: nil, message: nil)
        card.applyBatchSendItem(item)
        counters.record(item.outcome)
        if item.outcome == .rateLimited { stoppedByRateLimit = true }
      }
      setResult(counters)
      // Queued drafts refresh from the API via realtime `mailDraftChanged`.
      if !stoppedByRateLimit, counters.queued == 0 {
        didChangeBatch()
      }
    } catch is CancellationError {
      for card in activeCards { card.markBatchSendInterrupted() }
    } catch {
      guard active, !closed, self.operationID == operationID, !Task.isCancelled else {
        for card in activeCards { card.markBatchSendInterrupted() }
        return
      }
      didFail(error)
      let message = ChatRequestFailure.message(for: error)
      if Self.isConfirmedBatchRejection(error) {
        for card in activeCards { card.applyBatchSendRejection(message: message) }
        counters.failed += activeCards.count
      } else {
        for card in activeCards { card.markBatchSendInterrupted(message: message) }
        counters.awaitingConfirmation += activeCards.count
      }
      setResult(counters)
    }
  }

  func activate() {
    guard !closed else { return }
    active = true
  }

  func deactivate() {
    if reviewState != .idle {
      dismissReview()
      reviewState = .idle
      setWorking(false)
      // closeAll already releases the registry's retained interactions.
      if !closed { didEndOperation() }
    }
    active = false
    reviewStreamID = nil
    reviewTask?.cancel()
    reviewTask = nil
    operationID = nil
    operation?.cancel()
    operation = nil
  }

  func close() {
    closed = true
    checkpoint = nil
    deactivate()
  }

  private func snapshot<Value>(_ signal: Signal<Value>) -> Value {
    do { return try stateStore.get(signal) } catch {
      preconditionFailure("Cannot read the mail batch graph: \(error)")
    }
  }

  private func setWorking(_ value: Bool) {
    do { try stateStore.set(working, value) } catch {
      preconditionFailure("Cannot update the mail batch operation: \(error)")
    }
  }

  private func setReviewLoading(_ value: Bool) {
    do { try stateStore.set(reviewLoading, value) } catch {
      preconditionFailure("Cannot update the mail batch review state: \(error)")
    }
  }

  private func setResult(_ value: MailDraftBatchResult?) {
    do { try stateStore.set(result, value) } catch {
      preconditionFailure("Cannot update the mail batch result: \(error)")
    }
  }

  isolated deinit {
    reviewTask?.cancel()
    operation?.cancel()
  }
}

extension MailDraftBatchStore {
  func restoredSelection() -> MailDraftBatchSelection? {
    defer { checkpoint = nil }
    guard cards.first?.reviewsGmail == true, let checkpoint, checkpoint.expires > .now else {
      return nil
    }
    return MailDraftBatchSelection(remaining: checkpoint.ids, members: cards.map(\.id))
  }

  func dismissReview() {
    guard reviewState == .running else { return }
    reviewState = .dismissed
    for card in cards { card.dismissGmailReview(batchID: action.batchID) }
  }

  private func startReviewedBatch(_ targets: [MailSendTarget]) async {
    let token = UUID()
    reviewState = .running
    operationID = token
    setWorking(true)
    setResult(nil)
    didBeginOperation(self)
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      await performReviewedBatch(targets, token: token)
      guard operationID == token else { return }
      if reviewState == .running { checkpoint = nil }
      reviewState = .idle
      operationID = nil
      operation = nil
      setWorking(false)
      didEndOperation()
    }
    operation = task
    await task.value
  }

  private func admits(_ token: UUID) -> Bool {
    active && !closed && operationID == token && reviewState == .running && snapshot(enabled)
      && cards.first?.reviewsGmail == true
  }

  private func performReviewedBatch(_ targets: [MailSendTarget], token: UUID) async {
    var counters = MailDraftBatchResult()
    var stop = false
    for (index, target) in targets.enumerated() {
      guard !Task.isCancelled, admits(token), !stop else {
        counters.notStarted += targets.count - index
        break
      }
      guard let card = cardByID[target.id], snapshot(card.review).isReady else {
        counters.skipped += 1
        continue
      }
      checkpoint = (Set(targets[index...].map(\.id)), .now.advanced(by: .seconds(600)))
      let sent = card.sentCount
      var rateLimited = false
      await card.send(
        reviewed: target, batchID: action.batchID,
        onFailure: { error in
          let failure = MailDraftMutationFailure(
            error: error, sending: true, reviewedGmail: target.summary.provider == "gmail")
          rateLimited = failure.isRateLimited
          let status = (error as? APIClientError)?.statusCode
          stop = rateLimited || [401, 403, 426].contains(status ?? 0)
        },
        admission: { [weak self] in self?.admits(token) == true })
      guard !Task.isCancelled, operationID == token else { return }
      let review = snapshot(card.review)
      if card.sentCount > sent {
        counters.succeeded += 1
      } else if rateLimited {
        counters.notStarted += 1
      } else if card.requiresReadback {
        counters.awaitingConfirmation += 1
      } else if review.effectiveSummary?.status == .queued {
        counters.queued += 1
      } else if card.error != nil {
        counters.failed += 1
      } else {
        counters.skipped += 1
      }
      if !review.isReady || card.error == nil { counters.deselected.insert(card.id) }
      setResult(counters)
    }
    guard !Task.isCancelled, operationID == token else { return }
    setResult(counters)
    if !stop { didChangeBatch() }
  }
}

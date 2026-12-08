import CCState
import ChatData
import Foundation

/// Conversation-owned bounded-concurrency composition of the existing per-ID mail operations.
/// Selection and expansion belong to the sheet; only a confirmed ID snapshot enters this owner.
@MainActor
final class MailDraftBatchStore {
  private static let maxConcurrentSends = 3

  struct Item: Equatable, Identifiable {
    let id: String
    let draft: ChatMailDraft?
    let attempt: MailDraftCardStore.Attempt
    let isReady: Bool
  }

  let action: ChatMailDraftBatchAction
  let cards: [MailDraftCardStore]
  let stateStore: CCState.Store
  let items: Computed<[Item]>
  let workingValue: Computed<Bool>
  let activationValue: Computed<[Int]>
  private let working = CCState.State(false)
  private let enabled: Computed<Bool>
  private let didBeginOperation: @MainActor (MailDraftBatchStore) -> Void
  private let didEndOperation: @MainActor () -> Void
  private var operation: Task<Void, Never>?
  private var operationID: UUID?
  private var stoppedOperationID: UUID?
  private var active = false
  private var closed = false

  var isWorking: Bool { snapshot(workingValue) }
  var readyIDs: [String] { snapshot(items).filter(\.isReady).map(\.id) }

  init(
    action: ChatMailDraftBatchAction, cards: [MailDraftCardStore], graph: CCState.Store,
    enabled: Computed<Bool>, didBeginOperation: @escaping @MainActor (MailDraftBatchStore) -> Void,
    didEndOperation: @escaping @MainActor () -> Void
  ) {
    self.action = action
    self.cards = cards
    stateStore = graph
    self.enabled = enabled
    self.didBeginOperation = didBeginOperation
    self.didEndOperation = didEndOperation
    let working = working
    workingValue = Computed { try $0(working) }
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
          id: card.id, draft: review.draft, attempt: review.attempt, isReady: review.isReady)
      }
    }
  }

  func load() async {
    await readCards { await $0.load() }
  }

  func refresh() async {
    await readCards { await $0.refresh() }
  }

  private func readCards(_ read: @escaping @MainActor @Sendable (MailDraftCardStore) async -> Void)
    async
  {
    await withTaskGroup(of: Void.self) { group in
      for (index, card) in cards.enumerated() {
        if index >= 8 { _ = await group.next() }
        guard active, !closed, snapshot(enabled), !Task.isCancelled else {
          group.cancelAll()
          break
        }
        group.addTask { await read(card) }
      }
    }
  }

  func refresh(id: String) async {
    guard active, !closed, snapshot(enabled), !Task.isCancelled,
      let card = cards.first(where: { $0.id == id })
    else { return }
    await card.refresh()
  }

  func discard(id: String) async {
    guard active, !closed, operation == nil, snapshot(enabled), !Task.isCancelled,
      let card = cards.first(where: { $0.id == id })
    else { return }
    await card.discard { [weak self] in
      guard let self else { return false }
      return active && !closed && snapshot(enabled)
    }
  }

  private func canDispatch(operationID: UUID) -> Bool {
    active && !closed && self.operationID == operationID && stoppedOperationID != operationID
      && snapshot(enabled) && !Task.isCancelled
  }

  private func shouldStopBatch(status: Int?, code: String?, isRead: Bool) -> Bool {
    if let status, [401, 403, 426].contains(status) { return true }
    if status == 429 {
      return isRead || code == MailDraftCardStore.sendRateLimitedCode
    }
    return false
  }

  private func sendMember(_ card: MailDraftCardStore, operationID: UUID) async {
    guard canDispatch(operationID: operationID) else { return }
    do {
      // Catch edits, external sends, and failed authorization immediately before each turn.
      _ = try await card.readFresh()
      guard canDispatch(operationID: operationID) else { return }
      guard try stateStore.get(card.review).isReady else { return }
      await card.send { [weak self] in
        guard let self else { return false }
        return canDispatch(operationID: operationID)
      }
      guard active, !closed, self.operationID == operationID, !Task.isCancelled else { return }
      if shouldStopBatch(status: card.failureStatus, code: card.failureCode, isRead: false) {
        stoppedOperationID = operationID
      }
    } catch is CancellationError {
      return
    } catch {
      guard active, !closed, self.operationID == operationID, !Task.isCancelled else { return }
      let failure = error as? APIClientError
      if shouldStopBatch(
        status: failure?.statusCode, code: failure?.serverCode, isRead: true)
      {
        stoppedOperationID = operationID
      }
    }
  }

  /// The caller has shown native confirmation for this exact selected/all-ready snapshot.
  func send(ids: [String]) async {
    guard active, !closed, operation == nil, snapshot(enabled), !Task.isCancelled else { return }
    let requested = Set(ids.map { $0.lowercased() })
    let ready = Set(snapshot(items).filter(\.isReady).map(\.id))
    let selected = cards.filter { requested.contains($0.id) && ready.contains($0.id) }
    guard !selected.isEmpty else { return }
    let operationID = UUID()
    self.operationID = operationID
    stoppedOperationID = nil
    setWorking(true)
    didBeginOperation(self)
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      defer {
        setWorking(false)
        operation = nil
        self.operationID = nil
        if stoppedOperationID == operationID { stoppedOperationID = nil }
        didEndOperation()
      }
      await withTaskGroup(of: Void.self) { group in
        var nextIndex = 0
        var inFlight = 0
        func enqueueNext() {
          while inFlight < Self.maxConcurrentSends, nextIndex < selected.count,
            canDispatch(operationID: operationID)
          {
            let card = selected[nextIndex]
            nextIndex += 1
            inFlight += 1
            group.addTask { @MainActor [weak self] in
              guard let self else { return }
              await self.sendMember(card, operationID: operationID)
            }
          }
        }
        enqueueNext()
        while await group.next() != nil {
          inFlight -= 1
          enqueueNext()
        }
      }
    }
    operation = task
    await task.value
  }

  /// Dismissal stops future queued sends; it cannot roll back or replay a submitted per-ID write.
  func cancelSending() {
    operationID = nil
    operation?.cancel()
  }

  func activate() {
    guard !closed else { return }
    active = true
  }

  func deactivate() {
    active = false
    cancelSending()
  }

  func close() {
    closed = true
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

  isolated deinit { operation?.cancel() }
}

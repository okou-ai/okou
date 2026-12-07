import CCState
import ChatData
import Foundation

/// Conversation-owned serial composition of the existing per-ID mail operations.
/// Selection and expansion belong to the sheet; only a confirmed ID snapshot enters this owner.
@MainActor
final class MailDraftBatchStore {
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

  /// The caller has shown native confirmation for this exact selected/all-ready snapshot.
  func send(ids: [String]) async {
    guard active, !closed, operation == nil, snapshot(enabled), !Task.isCancelled else { return }
    let requested = Set(ids.map { $0.lowercased() })
    let ready = Set(snapshot(items).filter(\.isReady).map(\.id))
    let selected = cards.filter { requested.contains($0.id) && ready.contains($0.id) }
    guard !selected.isEmpty else { return }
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
      for card in selected {
        guard active, !closed, !Task.isCancelled, snapshot(enabled) else { break }
        do {
          // Catch edits, external sends, and failed authorization immediately before each turn.
          _ = try await card.readFresh()
          guard active, !closed, !Task.isCancelled, snapshot(enabled) else { break }
          guard try stateStore.get(card.review).isReady else { continue }
          await card.send { [weak self] in
            guard let self else { return false }
            return active && !closed && self.operationID == operationID && snapshot(enabled)
          }
          if let status = card.failureStatus, [401, 403, 426].contains(status) { break }
        } catch is CancellationError {
          break
        } catch {
          guard let failure = error as? APIClientError,
            [401, 403, 426].contains(failure.statusCode ?? 0)
          else {
            // The original per-ID read owns the error. Other independently ready items may proceed.
            continue
          }
          break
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

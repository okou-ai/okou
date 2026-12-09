import CCState
import ChatData
import Foundation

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
  let title: String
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
    action: ChatMailDraftBatchAction, title: String, cards: [MailDraftCardStore],
    graph: CCState.Store, enabled: Computed<Bool>,
    didBeginOperation: @escaping @MainActor (MailDraftBatchStore) -> Void,
    didEndOperation: @escaping @MainActor () -> Void
  ) {
    self.action = action
    self.title = title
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

  private func stopIfNeeded(after error: Error, operationID: UUID, isRead: Bool) {
    guard active, !closed, self.operationID == operationID, !Task.isCancelled,
      let failure = error as? APIClientError
    else { return }
    let status = failure.statusCode
    if [401, 403, 426].contains(status ?? 0)
      || failure.serverCode == MailDraftCardStore.rateLimitedCode
      || (isRead && status == 429)
    {
      stoppedOperationID = operationID
    }
  }

  private func sendMember(_ card: MailDraftCardStore, operationID: UUID) async {
    guard canDispatch(operationID: operationID) else { return }
    do {
      // Catch edits, external sends, and failed authorization immediately before each turn.
      _ = try await card.readFresh()
      guard canDispatch(operationID: operationID) else { return }
      guard try stateStore.get(card.review).isReady else { return }
      await card.send(
        onFailure: { [weak self] error in
          self?.stopIfNeeded(after: error, operationID: operationID, isRead: false)
        },
        admission: { [weak self] in self?.canDispatch(operationID: operationID) == true })
    } catch {
      stopIfNeeded(after: error, operationID: operationID, isRead: true)
    }
  }

  private func sendCards(_ selected: [MailDraftCardStore], operationID: UUID) async {
    let limit = Self.maxConcurrentSends
    await withTaskGroup(of: Void.self) { group in
      var inFlight = 0
      for card in selected {
        while inFlight >= limit {
          _ = await group.next()
          inFlight -= 1
        }
        guard canDispatch(operationID: operationID) else { break }
        inFlight += 1
        group.addTask { await self.sendMember(card, operationID: operationID) }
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
      await sendCards(selected, operationID: operationID)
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

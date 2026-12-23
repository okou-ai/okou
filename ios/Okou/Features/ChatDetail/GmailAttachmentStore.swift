import CCState
import ChatData
import Foundation

/// A chat owns the approval, not the lifetime of a recycled transcript row.
@MainActor
final class GmailAttachmentStore {
  enum Phase: Equatable {
    case inactive, review, working, submitted, closed, unavailable, unconfirmed
  }

  let card: ChatGmailAttachmentRequest
  let graph: CCState.Store
  let phase: Computed<Phase>
  let access: Computed<Task<ChatGmailAttachmentAccess, Error>>
  private let local = CCState.State(Phase.review)
  private let active = CCState.State(false)
  private let revision = CCState.State(0)
  private let client: APIClient
  private let connectors: ConnectorActionStore
  private let didFail: @MainActor (Error) -> Void
  private let didContinue: @MainActor () async -> Void
  private let retain: @MainActor (GmailAttachmentStore) -> Void
  private let release: @MainActor () -> Void
  private var operation: Task<Void, Never>?
  private var awaitingReceipt = false

  init(
    card: ChatGmailAttachmentRequest, client: APIClient, graph: CCState.Store,
    enabled: Computed<Bool>, connectors: ConnectorActionStore,
    didFail: @escaping @MainActor (Error) -> Void,
    didContinue: @escaping @MainActor () async -> Void,
    retain: @escaping @MainActor (GmailAttachmentStore) -> Void,
    release: @escaping @MainActor () -> Void
  ) {
    self.card = card
    self.graph = graph
    self.client = client
    self.connectors = connectors
    self.didFail = didFail
    self.didContinue = didContinue
    self.retain = retain
    self.release = release
    let local = local
    let active = active
    let revision = revision
    let phase = Computed<Phase> { get in
      guard try get(active), try get(enabled) else { return .inactive }
      return try get(local)
    }
    self.phase = phase
    access = Computed { get, options in
      guard try get(phase) == .review else { throw CancellationError() }
      _ = try get(revision)
      let signal = options.signal
      let task = Task { @MainActor in
        try Task.checkCancellation()
        let result = try await client.gmailAttachmentAccess(card)
        try signal.checkCancellation()
        return result
      }
      signal.onCancel { task.cancel() }
      return task
    }
  }

  func activate() {
    do { try graph.set(active, true) } catch { didFail(error) }
  }

  func deactivate() {
    do { try graph.set(active, false) } catch { didFail(error) }
    interrupt()
  }

  func interrupt() {
    operation?.cancel()
    do {
      if try graph.get(local) == .working {
        try graph.set(local, awaitingReceipt ? .unconfirmed : .review)
      }
    } catch { didFail(error) }
  }

  func refresh() {
    do {
      guard operation == nil, [.review, .unavailable, .unconfirmed].contains(try graph.get(phase))
      else { return }
      try graph.set(revision, update: { $0 + 1 })
      try graph.set(local, .review)
    } catch { didFail(error) }
  }

  func cancel() {
    do {
      guard operation == nil, try graph.get(phase) == .review else { return }
      try graph.set(local, .closed)
    } catch { didFail(error) }
  }

  func approve(
    _ reviewed: ChatGmailAttachmentAccess, permitsSharing: @escaping @MainActor () async -> Bool
  ) async {
    do {
      guard reviewed != .submitted, operation == nil, try graph.get(phase) == .review,
        !Task.isCancelled
      else { return }
      try graph.set(local, .working)
    } catch {
      didFail(error)
      return
    }
    retain(self)
    let task = Task { @MainActor in
      defer {
        operation = nil
        awaitingReceipt = false
        release()
      }
      do {
        try checkOwner()
        let allowed = await permitsSharing()
        try checkOwner()
        guard allowed else {
          try graph.set(local, .review)
          return
        }
        let result = try await submit(reviewed)
        try checkOwner()
        try graph.set(local, result)
        if result == .submitted { await didContinue() }
      } catch {
        guard !Task.isCancelled else { return }
        let rejected = (error as? APIClientError)?.statusCode.map { (400..<500).contains($0) }
        do {
          try graph.set(local, awaitingReceipt && rejected != true ? .unconfirmed : .unavailable)
        } catch { didFail(error) }
        if !(error is CancellationError) { didFail(error) }
      }
    }
    operation = task
    await task.value
  }

  private func checkOwner() throws {
    try Task.checkCancellation()
    guard try graph.get(phase) == .working else { throw CancellationError() }
  }

  private func submit(_ reviewed: ChatGmailAttachmentAccess) async throws -> Phase {
    try checkOwner()
    // Revalidate a cached card before starting OAuth, including after a different device acted.
    var current = try await client.gmailAttachmentAccess(card)
    try checkOwner()
    if current == .submitted { return .submitted }
    guard current == reviewed else { return .review }
    if current == .ready {
      awaitingReceipt = true
      current = try await client.approveGmailAttachments(card)
      try checkOwner()
      awaitingReceipt = false
      if current == .submitted { return .submitted }
    }
    guard case .connect(_, let expected) = current else { return .unavailable }
    guard
      let confirmed = try await connectors.authorizeGmail(
        threadID: card.threadID, reconnectID: expected)
    else { return .review }
    try checkOwner()
    // Only the attachment endpoint can compare Google's issuer and subject to the MCP account.
    awaitingReceipt = true
    let result = try await client.approveGmailAttachments(card, authorizedConnectionID: confirmed)
    return result == .submitted ? .submitted : .unavailable
  }

  isolated deinit { operation?.cancel() }
}

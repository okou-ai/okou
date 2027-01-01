import CCState
import ChatData
import Foundation

/// A verified request and its decision belong to the conversation, not to a transcript row.
@MainActor
final class ChatApprovalStore {
  final class Review: Sendable {
    let view: ChatActionView
    let duration: String?

    init(_ view: ChatActionView, selected: String?) {
      self.view = view
      let durations = view.approval?.durations ?? []
      duration = selected.flatMap { durations.contains($0) ? $0 : nil } ?? durations.first
    }
  }

  struct Presentation {
    enum ButtonState { case enabled, disabled, submitting }

    fileprivate enum Request {
      case loading(selected: String?)
      case loaded(Review)
      case failed(selected: String?)

      var duration: String? {
        switch self {
        case .loaded(let review): review.duration
        case .loading(let selected), .failed(let selected): selected
        }
      }
    }

    var activation: UUID?
    fileprivate var request = Request.loading(selected: nil)
    fileprivate var submitting: UUID?
    fileprivate var decisionWarning: String?

    var review: Review? {
      guard case .loaded(let review) = request else { return nil }
      return review
    }

    fileprivate var hasReceipt: Bool {
      guard let review else { return false }
      return review.view.status != "pending"
    }

    fileprivate mutating func applyStatus(_ result: Result<ChatActionView, Error>) {
      switch result {
      case .success(let response):
        request = .loaded(Review(response, selected: request.duration))
        if hasReceipt { decisionWarning = nil }
      case .failure(let error):
        // Keep only the choice until a fresh review validates it against the current policy.
        request = .failed(selected: ChatRequestFailure.isTransient(error) ? request.duration : nil)
      }
    }

    fileprivate mutating func finishDecision(with result: Result<ChatActionView, Error>) {
      submitting = nil
      applyStatus(result)
    }

    var isSubmitting: Bool { submitting != nil }

    var errorMessage: String? {
      if case .failed = request {
        return String(localized: "Unable to load this request.", table: "Approval")
      }
      return review != nil && !isSubmitting ? decisionWarning : nil
    }

    var inlineReview: Review? {
      guard let review, review.view.allowsInlineApproval, decisionWarning == nil else { return nil }
      return review
    }

    var pendingConnector: ChatActionView? {
      guard let view = review?.view, view.isConnectorAuthorization, view.status == "pending"
      else { return nil }
      return view
    }

    var canDecide: Bool {
      activation != nil && !isSubmitting && review?.view.approval != nil
    }

    func buttonState(for control: UUID) -> ButtonState {
      if submitting == control { return .submitting }
      return canDecide ? .enabled : .disabled
    }
  }

  let api: ChatActionClient
  let presentation: Computed<Presentation>
  private let graph: CCState.Store
  private let model = CCState.State(Presentation())
  private let revision = CCState.State(0)
  private let retain: @MainActor (ChatApprovalStore) -> Void
  private let release: @MainActor () -> Void
  private var readTask: Task<ChatActionView, Error>?
  private var iconTask: Task<ChatConnectorConfirmationIcon?, Error>?
  private var operation: Task<Bool, Never>?
  private var closed = false

  init(
    api: ChatActionClient, graph: CCState.Store,
    retain: @escaping @MainActor (ChatApprovalStore) -> Void,
    release: @escaping @MainActor () -> Void
  ) {
    self.api = api
    self.graph = graph
    self.retain = retain
    self.release = release
    let model = model
    presentation = Computed { get in try get(model) }
  }

  var current: Presentation {
    do { return try graph.get(model) } catch {
      preconditionFailure("Cannot read the approval graph: \(error)")
    }
  }

  private func update(_ change: (inout Presentation) -> Void) {
    var next = current
    change(&next)
    do { try graph.set(model, next) } catch {
      preconditionFailure("Cannot update the approval graph: \(error)")
    }
  }

  private lazy var lookup = makeLookup()
  private(set) lazy var confirmationIcon = makeConfirmationIcon()

  private func makeConfirmationIcon() -> Computed<Task<ChatConnectorConfirmationIcon?, Error>> {
    // A second row rechecks the action, but an unchanged target still has the same logo.
    let model = model
    let source = Computed<(activation: UUID, view: ChatActionView)?>(
      equals: {
        $0?.activation == $1?.activation
          && $0?.view.dialog.connectorTarget == $1?.view.dialog.connectorTarget
      },
      { get in
        let state = try get(model)
        guard let activation = state.activation, let view = state.pendingConnector
        else { return nil }
        return (activation, view)
      })
    return Computed { [weak self] get, options in
      guard let self, let request = try get(source) else { throw CancellationError() }
      let signal = options.signal
      let task = Task { @MainActor [api] in
        try Task.checkCancellation()
        let icon = try await api.confirmationIcon(for: request.view)
        try Task.checkCancellation()
        try signal.checkCancellation()
        return icon
      }
      iconTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  private func makeLookup() -> Computed<Task<ChatActionView, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed else { throw CancellationError() }
      _ = try get(revision)
      let signal = options.signal
      let task = Task { @MainActor [api] in
        try Task.checkCancellation()
        let response = try await api.read()
        try Task.checkCancellation()
        try signal.checkCancellation()
        return response
      }
      readTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  func activate() {
    guard !closed, current.activation == nil else { return }
    update { $0.activation = UUID() }
  }

  private func cancelReads() {
    readTask?.cancel()
    readTask = nil
    iconTask?.cancel()
    iconTask = nil
  }

  func deactivate() {
    cancelReads()
    update {
      if $0.isSubmitting {
        $0.activation = nil
      } else {
        $0 = Presentation(decisionWarning: $0.decisionWarning)
      }
    }
  }

  func close() {
    closed = true
    cancelReads()
    operation?.cancel()
    operation = nil
    update { $0 = Presentation() }
  }

  /// Recheck pending requests on mount and foreground, sharing any read already in flight.
  func load() async {
    let state = current
    guard state.activation != nil, !state.isSubmitting, !state.hasReceipt, !Task.isCancelled
    else { return }
    let result: Result<ChatActionView, Error>
    do {
      if readTask == nil { try graph.set(revision, update: { $0 + 1 }) }
      let task = try graph.get(lookup)
      if case .failed(let selected) = state.request {
        update { $0.request = .loading(selected: selected) }
      }
      result = await task.result
      // A decision or visibility change retires this read for every waiting row.
      guard readTask == task, !closed else { return }
      readTask = nil
    } catch {
      result = .failure(error)
    }
    update { $0.applyStatus(result) }
  }

  func select(_ duration: String, for review: Review) {
    let state = current
    guard state.canDecide, state.review === review, duration != review.duration,
      review.view.approval?.durations?.contains(duration) == true
    else { return }
    update { $0.request = .loaded(Review(review.view, selected: duration)) }
  }

  /// Claim the exact rendered review before verification can suspend or a second copy can tap.
  func decide(_ review: Review, allow: Bool, control: UUID) -> Task<Bool, Never>? {
    let state = current
    guard operation == nil, state.canDecide, state.review === review else { return nil }
    readTask?.cancel()
    readTask = nil
    retain(self)
    update { $0.submitting = control }
    let task = Task { @MainActor [self] in
      defer {
        operation = nil
        release()
        if Task.isCancelled, !closed { update { $0.submitting = nil } }
      }
      do {
        try Task.checkCancellation()
        let response = try await api.decide(
          review.view, allow: allow, duration: allow ? review.duration : nil)
        guard !closed, !Task.isCancelled else { return false }
        update { $0.finishDecision(with: .success(response)) }
        return true
      } catch {
        guard !closed, !Task.isCancelled else { return false }
        await reconcile(error)
        return false
      }
    }
    operation = task
    return task
  }

  private func reconcile(_ failure: Error) async {
    let result: Result<ChatActionView, Error>
    do {
      result = .success(try await api.read())
    } catch {
      result = .failure(error)
    }
    guard !closed, !Task.isCancelled else { return }
    update { state in
      state.finishDecision(with: result)
      guard !state.hasReceipt else { return }
      state.decisionWarning =
        (failure as? APIClientError)?.statusCode == 409
        ? String(localized: "Options changed. Review before approving.", table: "Approval")
        : String(localized: "Decision unconfirmed. Check the request status.", table: "Approval")
    }
  }

  isolated deinit {
    cancelReads()
    operation?.cancel()
  }
}

import ChatData
import Foundation
import Synchronization

struct MailSendNotice: Equatable, Identifiable {
  let id = UUID()
  let batchID: String?
  let message: String
}

/// A reviewed send can fail even when the next read finds a sent draft. Keep the
/// attempt outcome for batch accounting without pinning its message to the draft.
enum MailDraftFailure: Equatable {
  case inline(String)
  case reviewedSend(MailSendNotice)
}

/// The explicit Send or Discard: whether it is running, whether its outcome still needs a
/// read-only check, its failure, and how many sends the provider confirmed.
struct MailDraftAttempt: Equatable {
  var isWorking = false
  var requiresReadback = false
  var error: MailDraftFailure?
  var sentCount = 0
  var isReviewingGmail = false
  var gmailReview: GmailSendReview?
  // A rejection or paused approval still requires a fresh read before explicit retry.
  var canRetryAfterRead = false

  var sendNotice: MailSendNotice? {
    guard case .reviewedSend(let notice) = error else { return nil }
    return notice
  }
}

/// Atomic review state updated by full reads, streamed batch headers, and local mutations.
struct MailDraftReviewSnapshot: Equatable {
  var draft: ChatMailDraft?
  var summary: ChatMailReviewDraft?
  var isCurrent = false
  var loadFailed = false
  var isUnavailable = false

  static func confirmed(_ draft: ChatMailDraft?) -> Self {
    Self(
      draft: draft, summary: draft.map(ChatMailReviewDraft.init(draft:)),
      isCurrent: true, loadFailed: false, isUnavailable: draft == nil)
  }

  /// Applies a streamed NDJSON header item and returns the status to reconcile attempts against,
  /// plus whether any cached full draft should be detached from remote source.
  mutating func apply(
    _ item: ChatMailReviewItem, preservesTerminalWrite: Bool
  ) -> (reconcileStatus: ChatMailDraft.Status?, resetRemoteSource: Bool) {
    if item.failed == true {
      loadFailed = true
      isCurrent = false
      return (nil, false)
    }
    if preservesTerminalWrite {
      isCurrent = true
      return (nil, false)
    }
    guard let nextSummary = item.draft else {
      self = .confirmed(nil)
      return (.deleted, false)
    }
    let resetSource =
      draft != nil
      && (draft?.status != nextSummary.status
        || (nextSummary.gmailReview != nil && summary != nextSummary))
    if resetSource { draft = nil }
    summary = nextSummary
    loadFailed = false
    isUnavailable = false
    isCurrent = true
    return (nextSummary.status, resetSource)
  }
}

/// A confirmed decision snapshot for batch selection, never a replacement for the read Task.
struct MailDraftReview: Equatable {
  let draft: ChatMailDraft?
  let summary: ChatMailReviewDraft?
  let attempt: MailDraftAttempt
  let isActive: Bool
  let isCurrent: Bool
  let reviewFailed: Bool
  let reviewUnavailable: Bool

  var effectiveSummary: ChatMailReviewDraft? {
    draft.map(ChatMailReviewDraft.init(draft:)) ?? summary
  }

  var isReady: Bool {
    guard isActive, isCurrent, !attempt.isWorking, !attempt.requiresReadback,
      let current = effectiveSummary
    else { return false }
    return current.status == .draft && current.detailAvailable && !current.needsReconnect
      && !(current.to.isEmpty && current.cc.isEmpty && current.bcc.isEmpty)
  }

  var isDiscardable: Bool {
    guard isActive, isCurrent, !attempt.isWorking, !attempt.requiresReadback,
      let current = effectiveSummary
    else { return false }
    return current.status == .draft && current.detailAvailable && !current.needsReconnect
  }
}

/// What the card shows besides the draft: whether its row is active, and the attempt.
struct MailDraftPresentation: Equatable {
  var isActive = false
  /// Counts activations. Each activation asks the row to load the draft again.
  var activation = 0
  var attempt = MailDraftAttempt()
}

/// Sheet selection follows verified rows unless the user has made an explicit choice.
struct MailDraftBatchSelection {
  private(set) var ids = Set<String>()
  private var touched = Set<String>()

  init() {}

  init(remaining: Set<String>, members: [String]) {
    ids = remaining
    // Cached ready rows can disappear and return when the sheet refreshes its headers.
    // Only the remaining IDs may be automatically selected when they become ready.
    touched = Set(members).subtracting(remaining)
  }

  mutating func sync(ready: [String]) {
    ids.formIntersection(ready)
    ids.formUnion(ready.filter { !touched.contains($0) })
  }

  mutating func set(_ targets: Set<String>, selected: Bool) {
    touched.formUnion(targets)
    if selected { ids.formUnion(targets) } else { ids.subtract(targets) }
  }
}

/// Aggregated summary of one server-side batch send operation, matching Web's `MailResult`.
struct MailDraftBatchResult: Equatable {
  var succeeded = 0
  var queued = 0
  var failed = 0
  var awaitingConfirmation = 0
  var skipped = 0
  var notStarted = 0
  var deselected = Set<String>()

  var isClean: Bool {
    failed == 0 && awaitingConfirmation == 0 && notStarted == 0
  }

  mutating func record(_ outcome: ChatMailDraftBatchSendOutcome) {
    switch outcome {
    case .sent, .deleted: succeeded += 1
    case .queued: queued += 1
    case .sending: awaitingConfirmation += 1
    case .failed: failed += 1
    case .rateLimited, .notStarted: notStarted += 1
    case .skipped: skipped += 1
    }
  }
}

/// Pure outcome classification for one item returned by `POST /api/mail/drafts/send`.
struct MailDraftBatchItemTransition {
  let confirmedStatus: ChatMailDraft.Status?
  let requiresReadback: Bool
  let incrementSent: Bool
  let error: String?

  init(_ item: ChatMailDraftBatchSendItem) {
    switch item.outcome {
    case .sent:
      confirmedStatus = .sent
      requiresReadback = false
      incrementSent = true
      error = nil
    case .queued:
      confirmedStatus = .queued
      requiresReadback = false
      incrementSent = false
      error = nil
    case .deleted:
      confirmedStatus = .deleted
      requiresReadback = false
      incrementSent = false
      error = nil
    case .sending:
      confirmedStatus = .sending
      requiresReadback = true
      incrementSent = false
      error = item.message
    case .rateLimited:
      confirmedStatus = nil
      requiresReadback = false
      incrementSent = false
      error =
        item.message
        ?? String(localized: "Too many emails sent right now. Wait a moment and try again.")
    case .notStarted, .skipped:
      confirmedStatus = nil
      requiresReadback = false
      incrementSent = false
      error = item.message
    case .failed:
      confirmedStatus = nil
      requiresReadback = false
      incrementSent = false
      error =
        item.message
        ?? String(localized: "The mail provider rejected this email. Check the recipients.")
    }
  }
}

/// Pure classification for a standalone single-draft Send or Discard HTTP failure.
struct MailDraftMutationFailure {
  let message: String
  let isRateLimited: Bool
  let sendWasRejected: Bool
  let shouldReconcileRead: Bool

  init(error: Error, sending: Bool, reviewedGmail: Bool = false) {
    let apiError = error as? APIClientError
    let status = apiError?.statusCode
    let code = apiError?.serverCode
    let rateLimited =
      sending && code == MailDraftCardStore.rateLimitedCode
      && (status == 400 || status == 429 || (reviewedGmail && status == 409))
    isRateLimited = rateLimited
    if rateLimited || reviewedGmail {
      message = ChatRequestFailure.message(for: error)
    } else if let failure = apiError, sending, failure.statusCode == 400 {
      message = String(localized: "The mail provider rejected this email. Check the recipients.")
    } else if let failure = apiError, sending, failure.statusCode == 409 {
      message = String(localized: "This draft can no longer be sent.")
    } else {
      message = ChatRequestFailure.message(for: error)
    }
    sendWasRejected =
      !rateLimited && sending && [400, 401, 403, 404, 426].contains(status ?? 0)
    shouldReconcileRead =
      !rateLimited && sending && (status == 400 || status == 409)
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

extension ChatMailDraft.GmailReview {
  var reviewNotice: String? {
    switch self {
    case .ready: nil
    case .approval:
      String(localized: "Google needs your approval to show this email.", table: "MailBatch")
    case .trashing:
      String(
        localized: "Check Gmail to see whether this draft moved to Trash. Do not retry.",
        table: "MailBatch")
    case .trashed: String(localized: "Moved to Trash", table: "MailBatch")
    }
  }
}

extension ChatMailDraft {
  var gmailURL: URL? {
    var link = URLComponents(string: "https://mail.google.com/mail/")
    link?.queryItems = [URLQueryItem(name: "authuser", value: from)]
    if gmailReview == .trashed || gmailReview == .trashing {
      link?.fragment = "trash"
    } else if status == .sent, let gmailThreadId {
      link?.fragment = "all/" + gmailThreadId
    } else {
      link?.fragment = "drafts"
    }
    return link?.url
  }
}

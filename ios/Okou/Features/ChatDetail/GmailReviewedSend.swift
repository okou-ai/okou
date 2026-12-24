import ChatData
import Foundation

/// The immutable selection the user saw when opening confirmation.
struct MailSendTarget: Equatable {
  let id: String
  let summary: ChatMailReviewDraft
  let draft: ChatMailDraft?

  func matches(_ current: ChatMailDraft) -> Bool {
    summary == ChatMailReviewDraft(draft: current) && (draft == nil || draft == current)
  }
}

/// A sheet-local decision. A canceled or consumed action cannot dispatch a queued tap.
@MainActor
struct GmailDraftConfirmation {
  private(set) var pending: MailSendTarget?

  mutating func begin(_ target: MailSendTarget) {
    pending = target
  }

  mutating func cancel() {
    pending = nil
  }

  @discardableResult
  mutating func send(
    _ target: MailSendTarget, using card: MailDraftCardStore
  ) -> Task<Void, Never>? {
    guard pending == target else { return nil }
    pending = nil
    return Task {
      await card.send(reviewed: target, admission: { card.reviewsGmail })
    }
  }
}

struct GmailSendReview: Equatable {
  let id = UUID()
  let draftID: String
  let batchID: String?
  let draft: ChatMailDraft
  let approval: ChatGmailApproval
  var submitting: ChatElicitation.Option?
}

/// Card-owned interaction. Only the server can restore a previous challenge on a new send.
@MainActor
final class GmailReviewedSend {
  private enum Decision {
    case answer(ChatGmailAnswer)
    case changed
    case dismissed
  }

  let batchID: String?
  let action: ChatGmailAction
  private var waiter: CheckedContinuation<Decision, Never>?
  private var needsRead = false
  private var pendingAnswer: ChatGmailAnswer?
  private(set) var dismissed = false
  // A tap can be queued behind a realtime GET. Only dispatch ends the 202 pause.
  private(set) var awaitingApproval = false

  init(batchID: String?, action: ChatGmailAction) {
    self.action = action
    self.batchID = batchID
  }

  func dismiss() {
    dismissed = true
    pendingAnswer = nil
    resume(.dismissed)
  }

  func invalidate() {
    if waiter != nil {
      resume(.changed)
    } else {
      needsRead = true
    }
  }

  func choose(_ answer: ChatGmailAnswer) -> Bool {
    guard !dismissed, pendingAnswer == nil else { return false }
    if waiter != nil {
      resume(.answer(answer))
    } else {
      // A readback may already be checking this revision when the user taps.
      pendingAnswer = answer
    }
    return true
  }

  private func resume(_ decision: Decision) {
    let pending = waiter
    waiter = nil
    pending?.resume(returning: decision)
  }

  private func decision() async -> Decision {
    if dismissed || Task.isCancelled { return .dismissed }
    if needsRead {
      needsRead = false
      return .changed
    }
    if let pendingAnswer {
      self.pendingAnswer = nil
      return .answer(pendingAnswer)
    }
    return await withCheckedContinuation { waiter = $0 }
  }

  enum Result {
    case updated(ChatMailDraft)
    case changed(ChatMailDraft?)
    case declined
  }

  func perform(
    id: String, draft: ChatMailDraft, client: APIClient,
    admitted: @MainActor () -> Bool, present: @MainActor (GmailSendReview) -> Void
  ) async throws -> Result {
    var answer: ChatGmailAnswer?
    while !dismissed && admitted() {
      try Task.checkCancellation()
      awaitingApproval = false
      let response = try await client.reviewGmailDraft(action, id: id, draft: draft, answer: answer)
      try Task.checkCancellation()
      switch response {
      case .updated(let result): return .updated(result)
      case .declined: return .declined
      case .approval(let approval):
        guard !dismissed, admitted() else { return .declined }
        awaitingApproval = true
        let review = GmailSendReview(
          draftID: id, batchID: batchID, draft: draft, approval: approval)
        present(review)
        answer = nil
        while answer == nil {
          switch await decision() {
          case .dismissed: return .declined
          case .answer(let choice): answer = choice
          case .changed:
            // A send on another device can settle a prompt. Only read, never replay the write.
            let latest = try await client.mailDraft(id: id)
            try Task.checkCancellation()
            if let latest, action == .trash, latest.gmailReview == .trashed {
              return .updated(latest)
            }
            if let latest, action == .send, latest.status == .sent {
              return .updated(latest.withStatus(.sent, parts: draft))
            }
            if latest != draft { return .changed(latest) }
          }
        }
      }
    }
    return .declined
  }
}

import Foundation

/// One follow-up the server suggests for a completed user input.
public struct ChatRecommendedFollowup: Equatable, Sendable, Decodable {
  public enum Kind: String, Decodable, Sendable { case talk, generate, workflow, email }
  public enum GenerationType: String, Decodable, Sendable {
    case image, presentation, website
  }

  public let prompt: String
  public let kind: Kind
  public let generationType: GenerationType?

  public init(prompt: String, kind: Kind, generationType: GenerationType? = nil) {
    self.prompt = prompt
    self.kind = kind
    self.generationType = generationType
  }
}

/// The follow-up shown for one completed user input.
public struct ChatRecommendedFollowupSource: Equatable, Sendable {
  /// The completed user input the follow-ups were suggested for.
  public let eventID: String
  public let followups: [ChatRecommendedFollowup]

  public init(eventID: String, followups: [ChatRecommendedFollowup]) {
    self.eventID = eventID
    self.followups = followups
  }
}

/// The last semantic assistant event supplies Web's stable completion phrase and timestamp.
public struct ChatRunCompletion: Equatable, Sendable {
  /// The final UTF-16 code unit of the event ID, used by both clients to select the phrase.
  public let phraseSeed: UInt16
  public let createdAt: Date
}

/// Completion and the follow-up key follow the same run-turn ordering as the PWA,
/// independently of the transcript's rendering window and collapsed work rows.
enum ChatCompletionProjection {
  /// Visible semantic events in run-turn order. Hidden inputs, bookkeeping and queued
  /// automation are omitted; an interrupt reads as its run's cancellation.
  static func semanticTurns(rows: [ChatEvent]) -> [ChatEvent] {
    let revoked = Set(rows.compactMap(\.revokesEventId))
    let automation = Set(rows.filter { $0.eventType == .inputAutomation }.map(\.id))
    // Canonical rows carry the interrupt target in runId; the PWA's wire
    // projection names that same target interruptsRunId.
    let interrupted = Set(rows.filter { $0.eventType == .controlInterrupt }.compactMap(\.runId))
    var turns: [[ChatEvent]] = []
    var runTurns: [String: Int] = [:]
    for row in rows {
      guard !revoked.contains(row.id), row.eventType != .controlRevoke,
        row.eventType != .inputBudget, row.eventType != .usageRecorded,
        !(row.eventType == .inputAutomation && row.runId == nil),
        !(row.eventType == .inputRejected && row.revokesEventId.map(automation.contains) == true),
        !(row.eventType == .runCancelled && row.runId.map(interrupted.contains) == true)
      else { continue }
      let semantic: ChatEvent
      if row.eventType == .controlInterrupt, let runID = row.runId {
        semantic = ChatEvent(
          id: row.id, runId: runID, createdAt: row.createdAt, eventType: .runCancelled)
      } else {
        semantic = row
      }
      if let run = semantic.runId, let index = runTurns[run] {
        turns[index].append(semantic)
      } else {
        if let run = semantic.runId { runTurns[run] = turns.count }
        turns.append([semantic])
      }
    }
    return turns.flatMap { $0 }
  }

  static func completion(ordered: [ChatEvent], active: Bool) throws -> ChatRunCompletion? {
    guard !active else { return nil }
    guard let last = ordered.last, isAssistant(last.eventType), last.runId != nil,
      last.eventType != .runCancelled, last.eventType != .runFailed
    else { return nil }
    guard !hasStatusTail(ordered) else { return nil }
    guard let phraseSeed = last.id.utf16.last else {
      throw ChatError.invalidContract("A chat completion event is missing its ID.")
    }
    return ChatRunCompletion(phraseSeed: phraseSeed, createdAt: last.createdAt)
  }

  /// The key of the recommended follow-up, matching the PWA and the server: the latest visible
  /// user input, once its run completed and nothing newer was sent. A rejected input has none.
  static func latestCompletedUserEventID(ordered: [ChatEvent]) -> String? {
    guard let last = ordered.last, isAssistant(last.eventType),
      let index = ordered.lastIndex(where: {
        $0.eventType == .inputPrompt || $0.eventType == .inputAutomation
          || $0.eventType == .inputRejected
      })
    else { return nil }
    let input = ordered[index]
    guard input.eventType != .inputRejected, let runID = input.runId,
      ordered[index...].contains(where: { $0.eventType == .runCompleted && $0.runId == runID })
    else { return nil }
    return input.id
  }

  /// Inputs start a work phase; bookkeeping alone does not retire the previous
  /// outcome. An error after the phase's output anchor replaces the finished row.
  private static func hasStatusTail(_ ordered: [ChatEvent]) -> Bool {
    var phases: [[ChatEvent]] = []
    for row in ordered {
      if let run = row.runId, phases.last?.last?.runId == run, isAssistant(row.eventType) {
        phases[phases.count - 1].append(row)
      } else {
        phases.append([row])
      }
    }
    var hasTail = false
    for phase in phases {
      guard
        phase.contains(where: { row in
          !isAssistant(row.eventType)
            || hasStatusOutcome(row)
            || (row.eventType == .outputMessage || row.eventType == .outputError)
              && row.payload?.content?.isEmpty == false
        })
      else { continue }
      let anchor = phase.lastIndex { $0.eventType == .outputMessage }
      hasTail = phase.dropFirst((anchor ?? -1) + 1).contains(where: hasStatusOutcome)
    }
    return hasTail
  }

  private static func hasStatusOutcome(_ row: ChatEvent) -> Bool {
    row.eventType == .runFailed || row.eventType == .runCancelled
      || row.eventType == .outputError && row.outputError?.isEmpty == false
  }

  private static func isAssistant(_ type: ChatEventType) -> Bool {
    switch type {
    case .outputMessage, .outputError, .outputFollowups, .runCompleted, .runFailed, .runCancelled,
      .usageRecorded:
      true
    default: false
    }
  }
}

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
  /// The transcript keeps delivery history for work timing. Completion and sharing
  /// use visible events grouped by run. Both agree on the position of the final reply.
  static func orderedEvents(
    rows: [ChatEvent], revoked: Set<String>, interrupted: Set<String>
  ) -> (transcript: [ChatEvent], turns: [ChatEvent]) {
    let automation = Set(rows.filter { $0.eventType == .inputAutomation }.map(\.id))
    var turns: [[ChatEvent]] = []
    var runTurns: [String: Int] = [:]
    var steersByReply: [String: [ChatEvent]] = [:]
    // Only a completed turn with trailing prompts needs the original submission order.
    lazy var origins = rows.enumerated().reduce(into: [String: Int]()) { result, entry in
      let (index, row) = entry
      result[row.id] = row.revokesEventId.flatMap { result[$0] } ?? index
    }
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
        if semantic.eventType == .runCompleted, !revoked.isEmpty,
          turns[index].last?.eventType == .inputPrompt
        {
          placeFinalReplyAfterSteers(
            &turns[index], origins: origins, rows: rows, steersByReply: &steersByReply)
        }
        turns[index].append(semantic)
      } else {
        if let run = semantic.runId { runTurns[run] = turns.count }
        turns.append([semantic])
      }
    }
    let ordered = turns.flatMap { $0 }
    guard !steersByReply.isEmpty else { return (rows, ordered) }

    // Move just the confirmed prompts. Unrelated runs keep their existing positions.
    let moved = Set(steersByReply.values.joined().map(\.id))
    var transcript: [ChatEvent] = []
    transcript.reserveCapacity(rows.count)
    for row in rows where !moved.contains(row.id) {
      if let steers = steersByReply[row.id] { transcript.append(contentsOf: steers) }
      transcript.append(row)
    }
    return (transcript, ordered)
  }

  /// Delivery may confirm an earlier prompt after the reply. Only completion makes that reply final.
  private static func placeFinalReplyAfterSteers(
    _ turn: inout [ChatEvent], origins: [String: Int], rows: [ChatEvent],
    steersByReply: inout [String: [ChatEvent]]
  ) {
    guard var index = turn.lastIndex(where: { $0.eventType != .inputPrompt }),
      turn[index].eventType == .outputMessage, let reply = origins[turn[index].id]
    else { return }
    while index + 1 < turn.count, let prompt = origins[turn[index + 1].id], prompt < reply {
      let delivery = turn[index + 1]
      // A confirmation can cross midnight or precede an intermediate replacement on display.
      steersByReply[turn[index].id, default: []].append(
        ChatEvent(
          id: delivery.id, runId: delivery.runId, revokesEventId: delivery.revokesEventId,
          createdAt: rows[prompt].createdAt, eventType: .inputPrompt, payload: delivery.payload))
      turn.swapAt(index, index + 1)
      index += 1
    }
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
    case .outputMessage, .outputError, .runCompleted, .runFailed, .runCancelled,
      .usageRecorded:
      true
    default: false
    }
  }
}

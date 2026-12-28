import Foundation

public enum ChatEventProjection {
  public static func history(rows: [ChatEvent]) throws -> ChatHistory {
    let revoked = Set(rows.compactMap(\.revokesEventId))
    let terminals = rows.filter { $0.eventType.isTerminal }
    let terminated = Set(terminals.compactMap(\.runId))
    let interrupted = Set(rows.filter { $0.eventType == .controlInterrupt }.compactMap(\.runId))
    let activeRuns = Set(
      rows.filter {
        $0.eventType != .controlInterrupt && $0.eventType != .usageRecorded
          && !revoked.contains($0.id)
      }.compactMap(\.runId)
    ).subtracting(terminated)
    // Match PWA liveRunIdsFromChatEvents: first occurrence in authoritative event
    // order, not UUID sorting or the most recent event from an older run.
    var seenRuns = Set<String>()
    let orderedRuns = rows.compactMap { row -> String? in
      guard let runID = row.runId,
        !revoked.contains(row.id), row.eventType != .usageRecorded,
        seenRuns.insert(runID).inserted
      else { return nil }
      return runID
    }
    let queuedInputs = rows.filter {
      ($0.eventType == .inputPrompt || $0.eventType == .inputAutomation)
        && $0.runId == nil && !revoked.contains($0.id)
    }.sorted { left, right in
      let leftIsPrompt = left.eventType == .inputPrompt
      let rightIsPrompt = right.eventType == .inputPrompt
      if leftIsPrompt != rightIsPrompt { return leftIsPrompt }
      if left.createdAt != right.createdAt { return left.createdAt < right.createdAt }
      return left.id < right.id
    }.map(\.id)

    let (transcript, turns) = ChatCompletionProjection.orderedEvents(
      rows: rows, revoked: revoked, interrupted: interrupted)
    let messages = try makeMessages(
      rows: transcript, revoked: revoked, interrupted: interrupted, queuedInputs: queuedInputs)

    let state: ChatExecutionState
    if !activeRuns.isDisjoint(with: interrupted) {
      state = .stopping
    } else if !activeRuns.isEmpty {
      state = .running
    } else if !queuedInputs.isEmpty {
      state = .queued
    } else {
      switch terminals.last?.eventType {
      case .runCompleted: state = .completed
      case .runFailed: state = .failed
      case .runCancelled: state = .cancelled
      default: state = .idle
      }
    }
    let work = ChatWorkProjection.build(rows: transcript, messages: messages)
    return ChatHistory(
      messages: work.messages, executionState: state,
      activeRunIDs: activeRuns.subtracting(interrupted).sorted(),
      activityRunID: state == .running ? orderedRuns.last(where: activeRuns.contains) : nil,
      latestRunID: orderedRuns.last, queuedEventIDs: queuedInputs,
      persistedEventIDs: Set(rows.map(\.id)), inputReceipts: inputReceipts(rows),
      workSections: work.sections,
      readBoundary: ChatHistory.ReadBoundary(terminals: terminals),
      latestFailureID: latestFailure(
        rows: rows, messages: messages, revoked: revoked,
        hasQueuedInput: !queuedInputs.isEmpty),
      retiredFailureIDs: work.retiredFailureIDs,
      completion: try ChatCompletionProjection.completion(ordered: turns, active: state.isActive),
      latestCompletedUserEventID: ChatCompletionProjection.latestCompletedUserEventID(
        ordered: turns),
      terminatedRunIDs: terminated, runUsageAnchors: work.usageAnchors,
      sharePromptIDsByAnswer: ChatShareGroup.promptIDsByAnswer(ordered: turns))
  }

  /// Replacements refer to the original input even when it is outside the loaded history.
  private static func inputReceipts(_ rows: [ChatEvent]) -> [String: ChatInputReceipt] {
    var receipts: [String: ChatInputReceipt] = [:]
    for row in rows {
      switch row.eventType {
      case .inputPrompt:
        receipts[row.id.lowercased()] = .sent
        if let original = row.revokesEventId { receipts[original.lowercased()] = .sent }
      case .inputRejected, .controlRevoke:
        guard let original = row.revokesEventId else { continue }
        receipts[original.lowercased()] = row.eventType == .inputRejected ? .rejected : .revoked
      default: continue
      }
    }
    return receipts
  }

  private struct UserModelTracker {
    var previousRun: String?
    var previousModel: ChatUserMessage.Model?
    var hasPreviousRun = false

    mutating func modelChange(for row: ChatEvent, document: ChatUserMessage) -> ChatModelChange? {
      let run =
        row.runId.map { "run:\($0)" } ?? document.model.map { _ in "event:\(row.id)" }
      guard let run, run != previousRun else { return nil }
      var change: ChatModelChange?
      if hasPreviousRun, let previousModel, let model = document.model {
        if !previousModel.selectsSameModel(as: model) {
          change = .model(model)
        } else if previousModel.isFast != model.isFast {
          change = .fastMode(model.isFast)
        }
      }
      previousRun = run
      previousModel = document.model
      hasPreviousRun = true
      return change
    }
  }

  private struct MessageProjectionContext {
    let automationIDs: Set<String>
    let interrupted: Set<String>
    let queuedSet: Set<String>
    var seenInterruptRuns = Set<String>()
    var tracker = UserModelTracker()
  }

  private static func makeMessages(
    rows: [ChatEvent], revoked: Set<String>, interrupted: Set<String>, queuedInputs: [String]
  ) throws -> [ChatMessage] {
    var context = MessageProjectionContext(
      automationIDs: Set(rows.filter { $0.eventType == .inputAutomation }.map(\.id)),
      interrupted: interrupted, queuedSet: Set(queuedInputs))
    var messages: [ChatMessage] = []
    for row in rows where !revoked.contains(row.id) {
      if let message = try makeMessage(for: row, context: &context) {
        messages.append(message)
      }
    }
    return messages
  }

  private static func makeMessage(
    for row: ChatEvent, context: inout MessageProjectionContext
  ) throws -> ChatMessage? {
    switch row.eventType {
    case .inputPrompt, .inputRejected, .inputAutomation:
      return try makeUserMessage(for: row, context: &context)
    case .outputMessage:
      guard let content = row.payload?.content else {
        throw ChatError.invalidContract("Assistant output is missing its content.")
      }
      return makeNonUserMessage(for: row, role: .assistant, text: content, isError: false)
    case .runFailed:
      return makeNonUserMessage(
        for: row, role: .system,
        text: "This task failed. Open the chat on the Okou website for details.",
        isError: true, failure: ChatFailure(id: row.id, runFailureReason: row.failureReason))
    case .outputError:
      let fallback = "This task failed. Open the chat on the Okou website for details."
      return makeNonUserMessage(
        for: row, role: .system, text: row.outputError ?? fallback, isError: true,
        failure: ChatFailure(id: row.id, outputError: row.outputError ?? ""))
    case .controlInterrupt:
      guard let runID = row.runId, context.seenInterruptRuns.insert(runID).inserted else {
        return nil
      }
      return makeNonUserMessage(
        for: row, role: .system, text: "Run paused — resume anytime.", isError: false)
    case .runCancelled:
      if let runID = row.runId, context.interrupted.contains(runID) { return nil }
      return makeNonUserMessage(
        for: row, role: .system, text: "Run paused — resume anytime.", isError: false)
    default:
      return nil
    }
  }

  private static func makeUserMessage(
    for row: ChatEvent, context: inout MessageProjectionContext
  ) throws -> ChatMessage? {
    if row.eventType == .inputAutomation && row.payload?.userMessage == nil { return nil }
    if row.eventType == .inputRejected,
      row.revokesEventId.map(context.automationIDs.contains) == true
    {
      return nil
    }
    guard let document = row.payload?.userMessage, document.version == 1 else {
      throw ChatError.invalidContract("Unsupported user message document.")
    }
    try document.validate()
    let attachments = try document.attachments()
    let text = document.displayText
    let modelChange = context.tracker.modelChange(for: row, document: document)
    if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && attachments.isEmpty
      && document.annotation == nil
      && !document.bodyParts.contains(where: { $0.type == "artifact" })
    {
      return nil
    }
    return ChatMessage(
      id: row.id, role: .user, text: text, attachments: attachments, createdAt: row.createdAt,
      runID: row.runId, isQueued: context.queuedSet.contains(row.id),
      isError: row.eventType == .inputRejected,
      userMessage: document, inputError: row.inputError, modelChange: modelChange)
  }

  private static func makeNonUserMessage(
    for row: ChatEvent, role: ChatMessage.Role, text: String, isError: Bool,
    failure: ChatFailure? = nil
  ) -> ChatMessage? {
    guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
    return ChatMessage(
      id: row.id, role: role, text: text, createdAt: row.createdAt, runID: row.runId,
      isQueued: false, isError: isError, failure: failure)
  }

  /// PWA orders a run's events at its first occurrence and places queued inputs last.
  /// An older run's late failure must not revive actions after a newer turn.
  private static func latestFailure(
    rows: [ChatEvent], messages: [ChatMessage], revoked: Set<String>, hasQueuedInput: Bool
  ) -> String? {
    guard !hasQueuedInput else { return nil }
    var turns: [[ChatEvent]] = []
    var turnByRun: [String: Int] = [:]
    for row in rows where !revoked.contains(row.id) && row.eventType != .usageRecorded {
      if let runID = row.runId, let index = turnByRun[runID] {
        turns[index].append(row)
      } else {
        if let runID = row.runId { turnByRun[runID] = turns.count }
        turns.append([row])
      }
    }
    let visible = Dictionary(uniqueKeysWithValues: messages.map { ($0.id, $0) })
    var assistantGroup = false
    var groupRunID: String?
    var candidate: ChatFailure?
    for row in turns.joined() {
      switch row.eventType {
      case .inputPrompt, .inputAutomation, .inputBudget, .inputRejected, .controlInterrupt,
        .controlRevoke:
        assistantGroup = false
        groupRunID = nil
        candidate = nil
      default:
        if !assistantGroup || (groupRunID != nil && row.runId != nil && groupRunID != row.runId) {
          candidate = nil
          groupRunID = row.runId
        } else if groupRunID == nil {
          groupRunID = row.runId
        }
        assistantGroup = true
        if let message = visible[row.id] { candidate = message.failure }
      }
    }
    return candidate.flatMap { $0.isRunFailure || $0.outputError?.isEmpty == false ? $0.id : nil }
  }
}

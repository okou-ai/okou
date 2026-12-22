import Foundation

enum ChatWorkProjection {
  private struct Phase {
    let runID: String?
    var events: [ChatEvent]
  }

  struct Result {
    let messages: [ChatMessage]
    let sections: [ChatWorkSection]
    let usageAnchors: [String: String]
    let retiredFailureIDs: Set<String>
  }

  static func build(rows: [ChatEvent], messages: [ChatMessage]) -> Result {
    let byID = Dictionary(uniqueKeysWithValues: messages.map { ($0.id, $0) })
    let revoked = Set(rows.compactMap(\.revokesEventId))
    var inputTimes: [String: Date] = [:]
    for row in rows where isInput(row.eventType) {
      inputTimes[row.id] = row.revokesEventId.flatMap { inputTimes[$0] } ?? row.createdAt
    }
    func eventTime(_ row: ChatEvent) -> Date { inputTimes[row.id] ?? row.createdAt }
    var phases: [Phase] = []
    for row in rows
    where !revoked.contains(row.id) && row.eventType != .controlRevoke
      && row.eventType != .inputBudget
    {
      let runID = row.runId
      if let runID, phases.last?.runID == runID, !isInput(row.eventType) {
        phases[phases.count - 1].events.append(row)
      } else {
        phases.append(Phase(runID: runID, events: [row]))
      }
    }

    var endTimes: [Int: Date] = [:]
    var nextInputTime: Date?
    for index in phases.indices.reversed() {
      let events = phases[index].events
      let terminalTime = events.last { $0.eventType.isTerminal }.map(eventTime)
      endTimes[index] = [terminalTime, nextInputTime].compactMap { $0 }.min()
      if let input = events.first(where: { isInput($0.eventType) }) {
        nextInputTime = eventTime(input)
      }
    }

    var sections: [ChatWorkSection] = []
    var statusIDs = Set<String>()
    var latestStatusIDs = Set<String>()
    var historicalFailureIDs = Set<String>()
    var seenRuns = Set<String>()
    for (index, phase) in phases.enumerated() {
      let startsRun = phase.runID.map { seenRuns.insert($0).inserted } ?? false
      let outputs = phase.events.filter { $0.eventType == .outputMessage && byID[$0.id] != nil }
      let anchor = outputs.last
      let anchorIndex = anchor.flatMap { anchor in phase.events.firstIndex { $0.id == anchor.id } }
      let trailing = phase.events.dropFirst((anchorIndex ?? -1) + 1).filter {
        byID[$0.id]?.role == .system
      }
      statusIDs.formUnion(trailing.map(\.id))
      if phase.events.contains(where: { isInput($0.eventType) || byID[$0.id] != nil }) {
        // A new input retires the live outcome; historical failure facts stay readable.
        // Deduplicate repeated outcomes without discarding distinct recovery details.
        var seen = Set<String>()
        latestStatusIDs = Set(
          trailing.reversed().filter { row in
            guard let message = byID[row.id] else { return false }
            let outcome =
              row.eventType == .runFailed ? row.failureReason ?? "unknown" : message.text
            return seen.insert("\(row.eventType.rawValue):\(outcome)").inserted
          }.map(\.id))
        historicalFailureIDs.formUnion(latestStatusIDs.filter { byID[$0]?.failure != nil })
      }
      guard let runID = phase.runID, let anchor, let anchorIndex,
        let first = phase.events.first
      else { continue }
      let hidden = phase.events.prefix(anchorIndex).compactMap { event -> String? in
        guard let message = byID[event.id],
          message.role == .assistant || (message.role == .system && message.isError)
        else {
          return nil
        }
        return event.id
      }
      // A completed run can hand off to another without a new user turn.
      if startsRun, index > 0, first.eventType == .outputMessage,
        phases[index - 1].events.contains(where: { $0.eventType == .runCompleted }),
        let previous = sections.last,
        phases[index - 1].events.contains(where: { $0.id == previous.anchorMessageID })
      {
        sections[sections.count - 1] = ChatWorkSection(
          id: previous.id, anchorMessageID: anchor.id,
          hiddenMessageIDs: previous.hiddenMessageIDs + [previous.anchorMessageID] + hidden,
          stepCount: previous.stepCount + outputs.count,
          startTime: previous.startTime, endTime: endTimes[index])
        continue
      }
      sections.append(
        ChatWorkSection(
          id: "work:\(runID):\(first.id)", anchorMessageID: anchor.id,
          hiddenMessageIDs: hidden, stepCount: outputs.count - 1,
          startTime: eventTime(first), endTime: endTimes[index]))
    }
    let retiredFailureIDs = historicalFailureIDs.subtracting(latestStatusIDs)
    let visibleMessages = messages.filter {
      !statusIDs.contains($0.id) || latestStatusIDs.contains($0.id)
        || historicalFailureIDs.contains($0.id)
    }
    let renderedIDs = Set(visibleMessages.map(\.id)).subtracting(retiredFailureIDs)
    var usageAnchors: [String: String] = [:]
    for phase in phases {
      let assistant = phase.events.filter {
        renderedIDs.contains($0.id) && byID[$0.id]?.role != .user
      }
      // A visible terminal fact is an outcome even without diagnostic text.
      // A steer without output leaves the preceding phase's anchor intact.
      guard let runID = phase.runID, let anchor = assistant.last else { continue }
      usageAnchors[runID] = anchor.id
    }
    return Result(
      messages: visibleMessages, sections: sections, usageAnchors: usageAnchors,
      retiredFailureIDs: retiredFailureIDs)
  }

  private static func isInput(_ type: ChatEventType) -> Bool {
    type == .inputPrompt || type == .inputAutomation || type == .inputRejected
  }
}

extension ChatHistory {
  /// Outputs presented separately from the answer must neither bury the last reply
  /// nor count as work steps. Preserve section identity across expansion changes.
  public func workSections(excludingOutputs excluded: Set<String>) -> [ChatWorkSection] {
    guard !excluded.isEmpty else { return workSections }
    let outputs = Set(messages.lazy.filter { $0.role == .assistant }.map(\.id))
    return workSections.compactMap { section in
      let ids = section.hiddenMessageIDs + [section.anchorMessageID]
      let remaining = ids.filter { !excluded.contains($0) }
      guard remaining.count != ids.count else { return section }
      guard let index = remaining.lastIndex(where: outputs.contains) else { return nil }
      let hidden = remaining.prefix(index)
      return ChatWorkSection(
        id: section.id, anchorMessageID: remaining[index], hiddenMessageIDs: Array(hidden),
        stepCount: hidden.count(where: outputs.contains), startTime: section.startTime,
        endTime: section.endTime)
    }
  }
}

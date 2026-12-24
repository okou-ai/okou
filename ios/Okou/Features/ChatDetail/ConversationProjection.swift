import CCState
import ChatData
import ChatDomain
import Foundation

/// Confirmed conversation inputs and their projections share one resident owner.
/// Delivery, persistence and native window actions remain in ConversationStore.
/// Its values live in the workspace session's Store: ChatDetailView reads `value` through
/// CCStateSwiftUI, and owner logic uses the synchronous accessors. Nothing republishes the graph
/// through Observation.
@MainActor
final class ConversationProjection {
  private struct Stop {
    enum Status { case pending, rejected, unconfirmed }
    let event: ChatStopEvent
    var status: Status = .pending
  }

  private struct Input {
    var history: ChatHistory?
    var questions = ConversationQuestions()
    var stops: [ChatStopEvent.Target: Stop] = [:]

    var presentedHistory: ChatHistory? {
      guard let history, !stops.isEmpty else { return history }
      var runs = Set<String>()
      var queued = Set<String>()
      for (target, stop) in stops where stop.status != .rejected {
        switch target {
        case .run(let id): runs.insert(id)
        case .queued(let id): queued.insert(id)
        }
      }
      return history.stopping(runs: runs, queued: queued)
    }
    var pending: [ConversationStore.PendingMessage] = []
    var expanded: Set<String> = []
    var closed = false
  }

  /// What the transcript renders from this conversation, derived in one graph read.
  struct Value: Equatable {
    let history: ChatHistory?
    let stopIssue: String?
    let canRetryStop: Bool
    let pending: [ConversationStore.PendingMessage]
    let items: [ConversationItem]
    let chatFormsEnabled: Bool
    let pendingQuestion: ChatElicitation?
    let streamed: [ConversationStore.StreamedOutput]

    /// Sending a new message retires the previous run's completion and follow-up key together.
    var completion: ChatRunCompletion? { pending.isEmpty ? history?.completion : nil }
    /// The completed user input whose recommended follow-up may be shown.
    var followupKey: String? { pending.isEmpty ? history?.latestCompletedUserEventID : nil }
  }

  /// The workspace session's Store, which keeps this projection's values.
  let store: CCState.Store
  private let input = CCState.State(Input())
  private let streamedInput = CCState.State<[ConversationStore.StreamedOutput]>([])
  private let replaceStream: Command<Void, [ConversationStore.StreamedOutput]>
  private let messagesValue: Computed<[ChatMessage]>
  private let itemsValue: Computed<[ConversationItem]>
  private let durableMessageIDs: Computed<Set<String>>
  private let streamedValue: Computed<[ConversationStore.StreamedOutput]>
  /// Everything the transcript reads, for CCStateSwiftUI.
  let value: Computed<Value>
  let pendingMessages: Computed<[ConversationStore.PendingMessage]>
  let persistedEventIDs: Computed<Set<String>>
  let inputReceipts: Computed<[String: ChatInputReceipt]>
  private let write: Command<Void, (inout Input) -> Void>

  init(store: CCState.Store, featureSwitches: Computed<WorkspaceFeatureSwitches.Confirmed>? = nil) {
    self.store = store
    let input = input
    pendingMessages = Computed { get in try get(input).pending }
    persistedEventIDs = Computed { get in try get(input).history?.persistedEventIDs ?? [] }
    inputReceipts = Computed { get in try get(input).history?.inputReceipts ?? [:] }
    let streamedInput = streamedInput
    let messages = Computed<[ChatMessage]> { get in
      let value = try get(input)
      let persisted = value.history?.persistedEventIDs ?? []
      return (value.history?.messages ?? [])
        + value.pending.filter { !persisted.contains($0.id) }.map(\.message)
    }
    messagesValue = messages
    let chatFormsEnabled = Computed { get in
      guard let featureSwitches else { return false }
      return try get(featureSwitches).switches?.isEnabled("chatForms") == true
    }
    let items = Computed<[ConversationItem]> { get in
      let value = try get(input)
      return Self.items(
        messages: try get(messages), history: value.presentedHistory, expanded: value.expanded,
        standalone: try get(chatFormsEnabled) ? value.questions.standalone : [])
    }
    itemsValue = items
    // Only a live run needs the fallback IDs. Keep stream changes out of this dependency.
    let durableMessages = Computed { get in try get(input).history?.messages ?? [] }
    let messageIDs = Computed { get in
      Set(try get(durableMessages).lazy.map { $0.id.lowercased() })
    }
    durableMessageIDs = messageIDs
    let streamed = Computed<[ConversationStore.StreamedOutput]> { get in
      let outputs = try get(streamedInput)
      guard !outputs.isEmpty else { return [] }
      let persisted = try get(input).history?.persistedEventIDs ?? []
      let confirmed = try get(messageIDs)
      return outputs.filter {
        !$0.text.isEmpty && !persisted.contains($0.eventID) && !confirmed.contains($0.eventID)
      }
    }
    streamedValue = streamed
    value = Computed { get in
      let current = try get(input)
      let enabled = try get(chatFormsEnabled)
      return Value(
        history: current.presentedHistory,
        stopIssue: current.stops.values.contains { $0.status != .pending }
          ? String(localized: "Stopping has not been confirmed.") : nil,
        canRetryStop: current.stops.values.contains { $0.status == .rejected },
        pending: current.pending, items: try get(items),
        chatFormsEnabled: enabled,
        pendingQuestion: enabled && current.pending.isEmpty
          ? current.questions.pending(in: current.history) : nil,
        streamed: try get(streamed))
    }
    replaceStream = Command { context, value in try context.set(streamedInput, value) }
    write = Command { context, update in
      try context.set(
        input,
        update: { previous in
          var next = previous
          update(&next)
          return next
        })
    }
  }

  private var snapshot: Input { read(input) }

  /// The synchronous value of `value`, for a render whose graph read has not resolved.
  var currentValue: Value { read(value) }
  var history: ChatHistory? { snapshot.history }
  var questions: ConversationQuestions { snapshot.questions }
  var pending: [ConversationStore.PendingMessage] { snapshot.pending }
  var messages: [ChatMessage] { read(messagesValue) }
  var items: [ConversationItem] { read(itemsValue) }
  var streamed: [ConversationStore.StreamedOutput] { read(streamedValue) }

  func isPersisted(_ eventID: String) -> Bool {
    history?.persistedEventIDs.contains(eventID) == true
      || read(durableMessageIDs).contains(eventID)
  }

  func confirmHistory(_ history: ChatHistory?, questions: ConversationQuestions = .init()) {
    guard history != snapshot.history else { return }
    update {
      $0.history = history
      $0.questions = questions
      if let history, !$0.stops.isEmpty {
        let targets = Set(ChatStopEvent.targets(in: history))
        let persisted = Set(history.persistedEventIDs.map { $0.lowercased() })
        $0.stops = $0.stops.filter {
          targets.contains($0.key) && !persisted.contains($0.value.event.id)
        }
      }
      $0.expanded.formIntersection((history?.workSections ?? []).map(\.id))
    }
  }

  /// A new Stop covers current work. The banner retries only rejected writes, even if new
  /// work has arrived. An ambiguous response stays pending until history settles its target.
  func beginStop(retrying: Bool) -> [ChatStopEvent] {
    let current = snapshot
    guard let history = current.history else { return [] }
    let events = ChatStopEvent.targets(in: history).compactMap { target -> ChatStopEvent? in
      if let stop = current.stops[target] {
        return stop.status == .rejected ? stop.event : nil
      }
      return retrying ? nil : ChatStopEvent(target)
    }
    guard !events.isEmpty else { return [] }
    update { input in
      for event in events { input.stops[event.target] = Stop(event: event) }
    }
    return events
  }

  func recordStopFailures(_ failures: [ChatCommands.StopFailure]) {
    update { input in
      for failure in failures {
        let event = failure.event
        // Realtime history may already have settled this event while the request was in flight.
        guard input.stops[event.target]?.event.id == event.id else { continue }
        input.stops[event.target]?.status =
          ChatRequestFailure.isRejected(failure.error) ? .rejected : .unconfirmed
      }
    }
  }

  func replacePending(_ pending: [ConversationStore.PendingMessage]) {
    update { $0.pending = pending }
  }

  func publishStream(_ streamed: [ConversationStore.StreamedOutput]) {
    guard !snapshot.closed, streamed != read(streamedInput) else { return }
    do { try store.set(replaceStream, streamed) } catch {
      preconditionFailure("Cannot publish local streamed input: \(error)")
    }
  }

  func toggleWorkHistory(_ sectionID: String) {
    guard let section = history?.workSections.first(where: { $0.id == sectionID }),
      section.isCollapsible
    else { return }
    update {
      if !$0.expanded.insert(sectionID).inserted { $0.expanded.remove(sectionID) }
    }
  }

  func close() {
    update { $0.closed = true }
  }

  private func update(_ mutation: @escaping (inout Input) -> Void) {
    guard !snapshot.closed else { return }
    do { try store.set(write, mutation) } catch {
      preconditionFailure("Cannot update the local conversation projection: \(error)")
    }
  }

  private func read<T>(_ signal: Signal<T>) -> T {
    // Only synchronous local values and non-failing derivations live in this graph.
    // HTTP, replay, persistence and delivery errors retain their existing owners.
    do { return try store.get(signal) } catch {
      preconditionFailure("Cannot read the local conversation projection: \(error)")
    }
  }

  private static func items(
    messages: [ChatMessage], history: ChatHistory?, expanded: Set<String>, standalone: Set<String>
  ) -> [ConversationItem] {
    let sections = history?.workSections(excludingOutputs: standalone) ?? []
    var retiredFailures = history?.retiredFailureIDs ?? []
    var usageAnchors = history?.runUsageAnchors ?? [:]
    if let history, messages.count > history.messages.count {
      let tail = history.messages.reversed().prefix { $0.role == .system }
      retiredFailures.formUnion(tail.map(\.id))
      if let answer = history.messages.dropLast(tail.count).last, answer.role == .assistant,
        let runID = answer.runID, let anchor = usageAnchors[runID], retiredFailures.contains(anchor)
      {
        usageAnchors[runID] = answer.id
      }
    }
    let byID = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
    let headers = Dictionary(
      uniqueKeysWithValues: sections.map { ($0.hiddenMessageIDs.first ?? $0.anchorMessageID, $0) })
    let hiddenSections = Dictionary(
      uniqueKeysWithValues: sections.flatMap { section in
        section.hiddenMessageIDs.map { ($0, section) }
      })
    let collapsedSourcesByAnchor = collapsedSources(
      sections: sections, expanded: expanded, byID: byID)
    var items: [ConversationItem] = []
    for message in messages {
      if retiredFailures.contains(message.id) { continue }
      if let section = headers[message.id] {
        items.append(.work(section, expanded: expanded.contains(section.id)))
      }
      if let section = hiddenSections[message.id] {
        if section.isCollapsible && !expanded.contains(section.id) { continue }
        items.append(.message(message, isWorkHistory: true))
      } else if !standalone.contains(message.id) {
        items.append(
          .message(
            message, collapsedWorkSources: collapsedSourcesByAnchor[message.id] ?? []))
      }
      if let runID = message.runID, usageAnchors[runID] == message.id,
        history?.terminatedRunIDs.contains(runID) == true
      {
        items.append(.usage(runID: runID))
      }
    }
    return items
  }

  private static func collapsedSources(
    sections: [ChatWorkSection], expanded: Set<String>, byID: [String: ChatMessage]
  ) -> [String: [String]] {
    var result: [String: [String]] = [:]
    for section in sections where section.isCollapsible && !expanded.contains(section.id) {
      let sources = section.hiddenMessageIDs.compactMap { id -> String? in
        guard let message = byID[id], message.role == .assistant, !message.text.isEmpty else {
          return nil
        }
        return message.text
      }
      if !sources.isEmpty { result[section.anchorMessageID] = sources }
    }
    return result
  }
}

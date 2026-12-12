#if DEBUG || STAGING
  import CCState
  import ChatDomain
  import Foundation

  /// Confirmed conversation inputs and their projections share one resident owner.
  /// Delivery, persistence and native window actions remain in ConversationStore.
  /// Its values live in the workspace session's Store: ChatDetailView reads `value` through
  /// CCStateSwiftUI, and owner logic uses the synchronous accessors. Nothing republishes the graph
  /// through Observation.
  @MainActor
  final class BaseProjection {
    private struct Input {
      var history: ChatHistory?
      var interruptEvents: [String: String] = [:]
      var revokeEvents: [String: String] = [:]

      var presentedHistory: ChatHistory? {
        history?.stopping(runs: Set(interruptEvents.keys), queued: Set(revokeEvents.keys))
      }
      var pending: [ConversationStore.PendingMessage] = []
      var expanded: Set<String> = []
      var closed = false
    }

    /// What the transcript renders from this conversation, derived in one graph read.
    struct Value: Equatable {
      let history: ChatHistory?
      let pending: [ConversationStore.PendingMessage]
      let items: [ConversationItem]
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
    private let streamedValue: Computed<[ConversationStore.StreamedOutput]>
    /// Everything the transcript reads, for CCStateSwiftUI.
    let value: Computed<Value>
    let pendingMessages: Computed<[ConversationStore.PendingMessage]>
    private let write: Command<Void, (inout Input) -> Void>

    init(store: CCState.Store) {
      self.store = store
      let input = input
      pendingMessages = Computed { get in try get(input).pending }
      let streamedInput = streamedInput
      let messages = Computed<[ChatMessage]> { get in
        let value = try get(input)
        let persisted = value.history?.persistedEventIDs ?? []
        return (value.history?.messages ?? [])
          + value.pending.filter { !persisted.contains($0.id) }.map(\.message)
      }
      messagesValue = messages
      let items = Computed<[ConversationItem]> { get in
        let value = try get(input)
        return Self.items(
          messages: try get(messages), history: value.presentedHistory, expanded: value.expanded)
      }
      itemsValue = items
      let streamed = Computed<[ConversationStore.StreamedOutput]> { get in
        let value = try get(input)
        let persisted = value.history?.persistedEventIDs ?? []
        let messageIDs = Set((value.history?.messages ?? []).map { $0.id.lowercased() })
        return try get(streamedInput).filter {
          !$0.text.isEmpty && !persisted.contains($0.eventID)
            && !messageIDs.contains($0.eventID)
        }
      }
      streamedValue = streamed
      value = Computed { get in
        let current = try get(input)
        return Value(
          history: current.presentedHistory, pending: current.pending, items: try get(items),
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
    var pending: [ConversationStore.PendingMessage] { snapshot.pending }
    var messages: [ChatMessage] { read(messagesValue) }
    var items: [ConversationItem] { read(itemsValue) }
    var streamed: [ConversationStore.StreamedOutput] { read(streamedValue) }

    func confirmHistory(_ history: ChatHistory?) {
      guard history != snapshot.history else { return }
      update {
        $0.history = history
        let persisted = Set((history?.persistedEventIDs ?? []).map { $0.lowercased() })
        let queued = Set(history?.queuedEventIDs ?? [])
        $0.interruptEvents = $0.interruptEvents.filter { !persisted.contains($0.value) }
        $0.revokeEvents = $0.revokeEvents.filter {
          !persisted.contains($0.value) && queued.contains($0.key)
        }
        $0.expanded.formIntersection((history?.workSections ?? []).map(\.id))
      }
    }

    func interruptRuns(_ events: [String: String]) {
      stopWork(runs: events, queued: [:])
    }

    func stopWork(runs: [String: String], queued: [String: String]) {
      update {
        $0.interruptEvents.merge(runs) { _, newest in newest }
        $0.revokeEvents.merge(queued) { _, newest in newest }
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
      messages: [ChatMessage], history: ChatHistory?, expanded: Set<String>
    ) -> [ConversationItem] {
      let sections = history?.workSections ?? []
      var retiredFailures = history?.retiredFailureIDs ?? []
      var usageAnchors = history?.runUsageAnchors ?? [:]
      if let history, messages.count > history.messages.count {
        let tail = history.messages.reversed().prefix { $0.role == .system }
        retiredFailures.formUnion(tail.map(\.id))
        if let answer = history.messages.dropLast(tail.count).last, answer.role == .assistant,
          let runID = answer.runID, let anchor = usageAnchors[runID],
          retiredFailures.contains(anchor)
        {
          usageAnchors[runID] = answer.id
        }
      }
      let byID = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
      let headers = Dictionary(
        uniqueKeysWithValues: sections.map { ($0.hiddenMessageIDs.first ?? $0.anchorMessageID, $0) }
      )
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
        } else {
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

  extension BaseProjection {
    func isPersisted(_ eventID: String) -> Bool {
      history?.persistedEventIDs.contains(eventID) == true
        || history?.messages.contains(where: { $0.id.lowercased() == eventID }) == true
    }
  }
  @MainActor enum DeviceProjection {
    static func measure() -> String {
      let n = 5000
      let now = Date(timeIntervalSince1970: 0)
      let messages = (0..<n).map { _ in
        ChatMessage(
          id: UUID().uuidString, role: .assistant, text: "Example", createdAt: now, isQueued: false,
          isError: false)
      }
      let history = ChatHistory(
        messages: messages, executionState: .running, activeRunIDs: ["run"], queuedEventIDs: [])
      let id = UUID().uuidString.lowercased()
      var rows = [String]()
      for trial in 0...7 {
        var old = 0
        var new = 0
        for k in [trial % 2, 1 - trial % 2] {
          if k == 0 {
            old = Int(1000 * baseline(history, id).0)
          } else {
            new = Int(1000 * candidate(history, id).0)
          }
        }
        if trial > 0 { rows.append("\(old) \(new)") }
      }
      return rows.joined(separator: "; ")
    }
    @inline(never) static func baseline(_ history: ChatHistory, _ id: String) -> (Double, Double) {
      let proj = BaseProjection(store: CCState.Store())
      let cpu = clock_gettime_nsec_np(CLOCK_PROCESS_CPUTIME_ID)
      let wall = DispatchTime.now().uptimeNanoseconds
      proj.confirmHistory(history)
      precondition(proj.currentValue.items.count == history.messages.count)
      var out = ConversationStore.StreamedOutput(
        eventID: id, runID: "run", text: "", createdAt: Date(timeIntervalSince1970: 0))
      for i in 1...200 {
        precondition(!proj.isPersisted(id))
        if i % 20 == 0 {
          var changed = history
          changed.persistedEventIDs.insert(String(i))
          proj.confirmHistory(changed)
        }
        out.text += "text"
        if i % 5 == 0 {
          proj.publishStream([out])
          precondition(proj.currentValue.streamed.first?.text == out.text)
        }
      }
      let elapsed = Double(DispatchTime.now().uptimeNanoseconds - wall) / 1e6
      let usage = Double(clock_gettime_nsec_np(CLOCK_PROCESS_CPUTIME_ID) - cpu) / 1e6
      var next = history
      next.persistedEventIDs.insert(id)
      proj.confirmHistory(next)
      precondition(proj.streamed.isEmpty && proj.isPersisted(id))
      let msg = ChatMessage(
        id: id.uppercased(), role: .assistant, text: "Done", createdAt: out.createdAt,
        isQueued: false, isError: false)
      proj.confirmHistory(
        ChatHistory(
          messages: [msg], executionState: .completed, activeRunIDs: [], queuedEventIDs: []))
      precondition(proj.streamed.isEmpty && proj.isPersisted(id))
      proj.confirmHistory(nil)
      precondition(!proj.isPersisted(id) && proj.streamed == [out])
      return (usage, elapsed)
    }
    @inline(never) static func candidate(_ history: ChatHistory, _ id: String) -> (Double, Double) {
      let proj = ConversationProjection(store: CCState.Store())
      let cpu = clock_gettime_nsec_np(CLOCK_PROCESS_CPUTIME_ID)
      let wall = DispatchTime.now().uptimeNanoseconds
      proj.confirmHistory(history)
      precondition(proj.currentValue.items.count == history.messages.count)
      var out = ConversationStore.StreamedOutput(
        eventID: id, runID: "run", text: "", createdAt: Date(timeIntervalSince1970: 0))
      for i in 1...200 {
        precondition(!proj.isPersisted(id))
        if i % 20 == 0 {
          var changed = history
          changed.persistedEventIDs.insert(String(i))
          proj.confirmHistory(changed)
        }
        out.text += "text"
        if i % 5 == 0 {
          proj.publishStream([out])
          precondition(proj.currentValue.streamed.first?.text == out.text)
        }
      }
      let elapsed = Double(DispatchTime.now().uptimeNanoseconds - wall) / 1e6
      let usage = Double(clock_gettime_nsec_np(CLOCK_PROCESS_CPUTIME_ID) - cpu) / 1e6
      var next = history
      next.persistedEventIDs.insert(id)
      proj.confirmHistory(next)
      precondition(proj.streamed.isEmpty && proj.isPersisted(id))
      let msg = ChatMessage(
        id: id.uppercased(), role: .assistant, text: "Done", createdAt: out.createdAt,
        isQueued: false, isError: false)
      proj.confirmHistory(
        ChatHistory(
          messages: [msg], executionState: .completed, activeRunIDs: [], queuedEventIDs: []))
      precondition(proj.streamed.isEmpty && proj.isPersisted(id))
      proj.confirmHistory(nil)
      precondition(!proj.isPersisted(id) && proj.streamed == [out])
      return (usage, elapsed)
    }
  }

#endif

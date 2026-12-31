import CCState
import ChatData
import ChatDomain
import Foundation

/// The deck keeps its order for one visit. Only the visible card gets a read receipt.
@MainActor
final class ForYouStore {
  /// A plain toast for an action whose effect the page does not otherwise show, such as an
  /// automation enabled. A message sent or a card turned down has none: the card leaving the
  /// deck is the confirmation.
  struct Notice: Equatable {
    let text: String
  }
  /// One card this visit settled. Only their count is read: a new one plays the success haptic.
  struct Handled: Identifiable, Equatable {
    let id: String
  }
  private struct Selection {
    let cardID: String
    let optionID: String
    let direction: ComposerDraft?
    var model: ChatModelSelection?
    var effort: String?
    let newThreadID = UUID().uuidString
    let messageID = UUID().uuidString
    let sortID = UUID().uuidString
    var threadID: String?
    var prepared = false
  }
  private weak var workspace: WorkspaceStore?
  private let resources: WorkspaceResources
  private let feed: ForYouFeed
  private let commands: ChatCommands
  private var readIDs: Set<String> = []
  private var selections: [String: Selection] = [:]
  private struct ResponseID {
    let card: String
    let reason: ForYouFeedback?
    let id = UUID().uuidString
  }
  private var feedbackID: ResponseID?
  // A refresh begun before a deck action or newer load can restore a card or clear a newer error.
  private var deckRevision = 0
  private var reflectionRead = 0
  private let deckState = CCState.State(Deck())
  /// The visit's deck, kept in the workspace session's Store. Views resolve it; `deck` and its
  /// accessors serve actions and tests.
  let deckValue: Computed<Deck>
  let busyValue: Computed<Bool>
  let navigationState: Computed<NavigationState>

  var current: ForYouCard? { deck.current }
  var summary: Computed<Task<Bool, Error>> { resources.forYouSummary }

  init(
    workspace: WorkspaceStore, resources: WorkspaceResources, feed: ForYouFeed,
    commands: ChatCommands
  ) {
    self.workspace = workspace
    self.resources = resources
    self.feed = feed
    self.commands = commands
    let deckState = deckState
    deckValue = Computed { try $0(deckState) }
    busyValue = Computed { try $0(deckState).busy }
    navigationState = Computed { try $0(deckState).navigationState }
  }

  /// Clear transient feedback on entry. Unsettled reminders keep their confirmations.
  func beginVisit() async {
    guard workspace?.isClosed == false else { return }
    handled = []
    notice = nil
    await load()
  }

  /// A required update can close the workspace before the page disappears.
  func startAction(_ operation: @escaping @MainActor () async -> Void) -> Task<Void, Never>? {
    guard let workspace, !workspace.isClosed, !busy else { return nil }
    let task = Task { await operation() }
    workspace.sessionLifecycleTasks.track(task)
    return task
  }

  func load() async {
    guard !busy, workspace?.isClosed == false else { return }
    deckRevision += 1
    let revision = deckRevision
    let previous = current?.id
    do {
      let result = try await resources.loadForYou()
      try Task.checkCancellation()
      guard workspace?.isClosed == false, revision == deckRevision else { return }
      if let direction, !result.contains(where: { $0.id == direction.cardID }) { closeDirection() }
      updateDeck {
        $0.cards = result
        if !result.isEmpty { $0.reflection = nil }
        $0.position = previous.flatMap { id in result.firstIndex { $0.id == id } } ?? 0
        $0.loaded = true
        $0.error = nil
      }
    } catch is CancellationError {
    } catch {
      workspace?.reportWorkspaceFailure(error)
      guard workspace?.isClosed == false, revision == deckRevision else { return }
      self.error = error.localizedDescription
    }
  }

  /// The optional letter belongs only to the completed visit. Its absence or a failed
  /// read must leave the way back to chats available.
  func loadReflection() async {
    guard !Task.isCancelled, workspace?.isClosed == false, deck.loaded, deck.cards.isEmpty,
      deck.error == nil
    else { return }
    // A pull to refresh can finish before the panel's initial read.
    reflectionRead += 1
    let read = reflectionRead
    let text: String?
    do {
      text = try await feed.reflection()
    } catch is CancellationError {
      return
    } catch {
      guard !Task.isCancelled, (error as? URLError)?.code != .cancelled else { return }
      workspace?.reportWorkspaceFailure(error)
      text = nil
    }
    guard read == reflectionRead, !Task.isCancelled, workspace?.isClosed == false,
      deck.cards.isEmpty, deck.error == nil
    else { return }
    updateDeck { $0.reflection = text }
  }

  func read(_ id: String) async {
    guard workspace?.isClosed == false, current?.id == id, !readIDs.contains(id) else { return }
    do {
      try Task.checkCancellation()
      try await feed.markRead(id)
      try Task.checkCancellation()
      guard workspace?.isClosed == false else { return }
      readIDs.insert(id)
      try resources.refreshForYouSummary()
    } catch is CancellationError {
    } catch {
      guard !Task.isCancelled, (error as? URLError)?.code != .cancelled else { return }
      workspace?.reportWorkspaceFailure(error)
      guard workspace?.isClosed == false else { return }
      workspace?.requestRefresh(.forYou)
    }
  }

  func respond(_ card: ForYouCard, reason: ForYouFeedback?) async {
    guard current?.id == card.id else { return }
    await perform {
      if feedbackID?.card != card.id || feedbackID?.reason != reason {
        feedbackID = ResponseID(card: card.id, reason: reason)
      }
      guard let id = feedbackID?.id else { return }
      do {
        try await feed.feedback(card, reason: reason, id: id)
      } catch let failure as APIClientError {
        // Settled on another device: it leaves the deck all the same.
        guard failure.statusCode == 409 else { throw failure }
        guard workspace?.isClosed == false else { return }
        remove(card)
        feedbackID = nil
        return
      }
      guard workspace?.isClosed == false else { return }
      record(card)
      remove(card)
      feedbackID = nil
    }
  }

  func dismissEvent(_ card: ForYouCard) async {
    await resolveEvent(card, enabling: nil)
  }

  func enableAutomation(_ card: ForYouCard) async {
    guard !deck.isEnableConfirmed, case .automation(let event) = card.content else { return }
    await resolveEvent(card, enabling: event)
  }

  private func resolveEvent(_ card: ForYouCard, enabling automation: ForYouAutomation?) async {
    // A delayed consent callback must still refer to the front card.
    guard current?.id == card.id else { return }
    await perform(automation == nil ? .dismissEvent : .enableAutomation) {
      notice = nil
      if let automation {
        try await feed.enableAutomation(automation)
        guard workspace?.isClosed == false else { return }
      }
      do {
        try await feed.dismissEvent(card.id)
      } catch {
        guard automation != nil else { throw error }
        workspace?.reportWorkspaceFailure(error)
        guard workspace?.isClosed == false else { return }
        // Leaving the page during dismissal cannot undo the confirmed activation.
        updateDeck { $0.confirmedEnableEventIDs.insert(card.id) }
        return
      }
      guard workspace?.isClosed == false else { return }
      if automation != nil {
        notice = Notice(text: String(localized: "Automation enabled", table: "ForYou"))
      }
      record(card)
      remove(card)
    }
  }

  /// Reuse send and feedback identities across a lost response, including a failed follow-up consume.
  func choose(_ card: ForYouCard, option: ForYouOption) async -> Bool {
    guard current?.id == card.id else { return false }
    var openChat = false
    await perform {
      let attempt = try beginSelection(card, optionID: option.id)
      if let id = option.threadId {
        guard let workspace,
          await workspace.openChatLink(.init(threadID: id)),
          let composer = workspace.conversation(for: id)?.composer
        else { throw ChatError.composerUnavailable }
        if !attempt.prepared {
          try await composer.prependSuggestion(option.draft)
          selections[card.id]?.prepared = true
        }
      } else if !attempt.prepared {
        try await send(option.draft, target: nil, attempt: attempt)
        selections[card.id]?.prepared = true
      }
      guard workspace?.isClosed == false else { return }
      do {
        try await feed.consume(card, optionID: option.id)
      } catch let failure as APIClientError {
        guard failure.statusCode == 409 else { throw failure }
        // The local draft or sent message is already durable even if another device consumed the card.
      }
      guard workspace?.isClosed == false else { return }
      openChat = option.threadId != nil
      record(card)
      remove(card)
    }
    return openChat && error == nil
  }

  /// Opens the input at once when its chat needs no check: a new chat, or one the list already
  /// holds. False leaves an unknown chat to `openDirection`, which checks it first.
  func openListedDirection(_ card: ForYouCard) -> Bool {
    guard case .suggestion(let suggestion) = card.content, let workspace else { return false }
    let target = suggestion.customOption.threadId
    guard target == nil || workspace.list.threads.contains(where: { $0.id == target }) else {
      return false
    }
    guard !busy, current?.id == card.id, !workspace.isClosed else { return true }
    closeDirection()
    direction = ForYouDirection(
      cardID: card.id, threadID: target, commands: commands, workspace: workspace)
    return true
  }

  func openDirection(_ card: ForYouCard) async {
    guard case .suggestion(let suggestion) = card.content, current?.id == card.id, let workspace
    else { return }
    await perform {
      let target = try await availableThread(suggestion.customOption.threadId)
      try Task.checkCancellation()
      guard current?.id == card.id, !workspace.isClosed else { return }
      closeDirection()
      direction = ForYouDirection(
        cardID: card.id, threadID: target, commands: commands, workspace: workspace)
    }
  }

  func closeDirection() {
    direction?.close()
    direction = nil
  }

  func sendDirection(_ card: ForYouCard, from editor: ForYouDirection) async {
    guard direction === editor, current?.id == card.id, editor.composer.attachments.isReady,
      editor.composer.canSend, editor.models.canSend
    else { return }
    // Ending native editing commits marked text and lowers the keyboard before capturing the note.
    editor.composer.editor.dismissKeyboard()
    await perform {
      try Task.checkCancellation()
      let draft = try card.directionDraft(note: editor.composer.value)
      let attempt = try beginSelection(
        card, optionID: "custom", direction: draft, models: editor.models)
      editor.models.isSending = true
      defer { editor.models.isSending = false }
      try await send(draft, target: editor.models.threadID, attempt: attempt)
      guard workspace?.isClosed == false else { return }
      record(card)
      // Accepting the annotated message consumes the card on the server.
      remove(card)
    }
  }

  func openSource(_ id: String) async {
    guard let sidebar = workspace?.sidebarInteraction, sidebar.path == [.forYou] else { return }
    await perform {
      if await open(id), !Task.isCancelled, sidebar.path == [.forYou] {
        sidebar.path.append(.chat)
      }
    }
  }

  func open(_ id: String) async -> Bool {
    guard let workspace else { return false }
    let opened = await workspace.openChatLink(.init(threadID: id))
    if !opened, !Task.isCancelled {
      error = workspace.chatLinkError ?? String(localized: "Couldn’t open this chat.")
      workspace.dismissChatLinkError()
    }
    return opened
  }

  private func beginSelection(
    _ card: ForYouCard, optionID: String, direction: ComposerDraft? = nil,
    models: ChatModelSelectionStore? = nil
  ) throws
    -> Selection
  {
    if let selection = selections[card.id] {
      guard selection.optionID == optionID && selection.direction == direction
      else { throw ForYouUnconfirmedChoice() }
      return selection
    }
    let attempt = Selection(
      cardID: card.id, optionID: optionID, direction: direction,
      model: models.flatMap { $0.models.configuration == nil ? nil : $0.selection },
      effort: models?.requestedEffort)
    selections[card.id] = attempt
    return attempt
  }

  private func availableThread(_ id: String?) async throws -> String? {
    guard let id else { return nil }
    do {
      try await feed.checkThread(id)
      return id
    } catch APIClientError.http(404, _, _, _) { return nil }
  }

  private func send(_ draft: ComposerDraft, target: String?, attempt: Selection) async throws {
    guard let document = draft.draftUserMessage, document.isSupported, let workspace,
      !workspace.isClosed
    else {
      throw ChatError.composerUnavailable
    }
    var destination = selections[attempt.cardID]?.threadID
    if destination == nil { destination = try await availableThread(target) }
    try Task.checkCancellation()
    guard !workspace.isClosed else { throw CancellationError() }
    if destination == nil {
      let thread = try await commands.createThread(
        modelSelection: attempt.model,
        reasoningEffort: attempt.effort,
        clientThreadID: attempt.newThreadID)
      try Task.checkCancellation()
      guard !workspace.isClosed else { throw CancellationError() }
      workspace.list.insertCreated(thread)
      destination = thread.id
    }
    guard let destination else { throw ChatError.composerUnavailable }
    selections[attempt.cardID]?.threadID = destination
    _ = try await commands.send(
      threadID: destination, text: document.text,
      attachments: (draft.draftAttachments ?? []).map(\.attachment),
      document: document, clientEventID: attempt.messageID, chatThreadSortEventID: attempt.sortID)
    workspace.requestRefresh(.threadList)
  }

  private func record(_ card: ForYouCard) {
    handled.removeAll { $0.id == card.id }
    handled.append(Handled(id: card.id))
  }

  private func remove(_ card: ForYouCard) {
    if direction?.cardID == card.id { closeDirection() }
    updateDeck { deck in
      deck.cards.removeAll { $0.id == card.id }
      deck.confirmedEnableEventIDs.remove(card.id)
      deck.position = min(deck.position, max(0, deck.cards.count - 1))
    }
    selections[card.id] = nil
    workspace?.requestRefresh(.forYou)
  }

  private func perform(_ action: Action = .suggestion, _ operation: () async throws -> Void) async {
    guard !busy, workspace?.isClosed == false else { return }
    deckRevision += 1
    updateDeck {
      $0.pendingAction = action
      $0.error = nil
    }
    defer { updateDeck { $0.pendingAction = nil } }
    do {
      try await operation()
    } catch is CancellationError {} catch {
      workspace?.reportWorkspaceFailure(error)
      guard workspace?.isClosed == false else { return }
      self.error = error.localizedDescription
    }
  }
}

extension ForYouStore {
  enum Action: Equatable {
    case suggestion, enableAutomation, dismissEvent
  }

  enum NavigationState: Equatable {
    case empty, showingCard, busy
  }

  /// The visit's cards and the one in front, the load and action phases, the last failure and
  /// notice, the cards it settled, and the open direction composer, which compares by identity.
  struct Deck: Equatable {
    var cards: [ForYouCard] = []
    var position = 0
    var loaded = false
    var reflection: String?
    var pendingAction: Action?
    var error: String?
    var notice: Notice?
    // The feed only returns the highest-priority cards. Absence from a page cannot confirm
    // dismissal. Keep the result by event ID until dismissal succeeds or the workspace ends.
    var confirmedEnableEventIDs: Set<String> = []
    var handled: [Handled] = []
    var direction: ForYouDirection?

    var current: ForYouCard? { cards.indices.contains(position) ? cards[position] : nil }
    var isEnableConfirmed: Bool { current.map { confirmedEnableEventIDs.contains($0.id) } ?? false }
    var busy: Bool { pendingAction != nil }

    var navigationState: NavigationState {
      if busy { return .busy }
      return cards.isEmpty ? .empty : .showingCard
    }

    static func == (lhs: Self, rhs: Self) -> Bool {
      lhs.cards == rhs.cards && lhs.position == rhs.position && lhs.loaded == rhs.loaded
        && lhs.pendingAction == rhs.pendingAction && lhs.error == rhs.error
        && lhs.notice == rhs.notice && lhs.reflection == rhs.reflection
        && lhs.confirmedEnableEventIDs == rhs.confirmedEnableEventIDs
        && lhs.handled == rhs.handled && lhs.direction === rhs.direction
    }
  }

  /// The current value of `deckValue`.
  var deck: Deck {
    // A synchronous local business value, not a network or persistence boundary.
    do { return try resources.store.get(deckValue) } catch {
      preconditionFailure("Cannot read the For you deck: \(error)")
    }
  }
  private(set) var cards: [ForYouCard] {
    get { deck.cards }
    set { updateDeck { $0.cards = newValue } }
  }
  private(set) var loaded: Bool {
    get { deck.loaded }
    set { updateDeck { $0.loaded = newValue } }
  }
  var busy: Bool { deck.busy }
  var error: String? {
    get { deck.error }
    set { updateDeck { $0.error = newValue } }
  }
  var notice: Notice? {
    get { deck.notice }
    set { updateDeck { $0.notice = newValue } }
  }
  private(set) var handled: [Handled] {
    get { deck.handled }
    set { updateDeck { $0.handled = newValue } }
  }
  private(set) var direction: ForYouDirection? {
    get { deck.direction }
    set { updateDeck { $0.direction = newValue } }
  }

  private func updateDeck(_ change: (inout Deck) -> Void) {
    var next = deck
    change(&next)
    guard next != deck else { return }
    do { try resources.store.set(deckState, next) } catch {
      preconditionFailure("Cannot publish the For you deck: \(error)")
    }
  }
}

/// An earlier choice on a card has no confirmed result yet: only choosing it again can tell
/// whether it went through, so nothing else on the card starts until then. The banner says just
/// that, not that chat data is unreadable.
private struct ForYouUnconfirmedChoice: LocalizedError {
  var errorDescription: String? {
    String(localized: "Retry the previous action to confirm its result.")
  }
}

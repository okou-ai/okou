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
  private enum Preset {
    case newChat(title: String, draft: ComposerDraft)
    case existingChat(String, draft: ComposerDraft)
  }
  private struct Selection {
    let cardID: String
    let optionID: String
    let direction: ComposerDraft?
    let preset: Preset?
    var model: ChatModelSelection?
    var effort: String?
    var options: ChatComposerOptions?
    var computerAccess: ChatComputerAccess?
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

  /// A visit starts without the previous one's confirmations.
  func beginVisit() async {
    handled = []
    notice = nil
    await load()
  }

  func load() async {
    guard !busy else { return }
    let previous = current?.id
    do {
      let result = try await resources.loadForYou()
      try Task.checkCancellation()
      if let direction, !result.contains(where: { $0.id == direction.cardID }) { closeDirection() }
      updateDeck {
        $0.cards = result
        $0.position = previous.flatMap { id in result.firstIndex { $0.id == id } } ?? 0
        $0.loaded = true
        $0.error = nil
      }
    } catch is CancellationError {
    } catch { self.error = error.localizedDescription }
  }

  func read(_ id: String) async {
    guard current?.id == id, !readIDs.contains(id) else { return }
    do {
      try Task.checkCancellation()
      try await feed.markRead(id)
      readIDs.insert(id)
      try resources.refreshForYouSummary()
    } catch is CancellationError {
    } catch { workspace?.requestRefresh(.forYou) }
  }

  func respond(_ card: ForYouCard, reason: ForYouFeedback?) async {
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
        remove(card)
        return
      }
      record(card)
      remove(card)
      feedbackID = nil
    }
  }

  func resolve(_ card: ForYouCard, event: ForYouAutomation, enable: Bool) async {
    await perform {
      try await feed.resolve(event, cardID: card.id, enable: enable)
      // Enabling did something worth a word; dismissing an event, like a card, says nothing.
      notice = enable ? Notice(text: String(localized: "Automation enabled")) : nil
      record(card)
      remove(card)
    }
  }

  /// Keep the selected destination and input identity through an unconfirmed delivery.
  func choose(_ card: ForYouCard, option: ForYouOption) async -> Bool {
    guard case .suggestion(let suggestion) = card.content else { return false }
    var openChat = false
    var refresh = false
    await perform {
      let preset =
        option.threadId.map { Preset.existingChat($0, draft: option.draft) }
        ?? .newChat(title: suggestion.title, draft: option.draft)
      let attempt = try beginSelection(card, optionID: option.id, preset: preset)
      switch attempt.preset {
      case .existingChat(let id, let draft):
        defer {
          // A failed handoff leaves the next selection free to use a refreshed option.
          if selections[card.id]?.prepared == false { selections[card.id] = nil }
        }
        guard let workspace,
          await workspace.openChatLink(.thread(id: id, runID: nil)),
          let composer = workspace.conversation(for: id)?.composer
        else { throw ChatError.composerUnavailable }
        if !attempt.prepared {
          try await composer.prependSuggestion(draft)
          selections[card.id]?.prepared = true
        }
        openChat = true
        do {
          try await feed.consume(card, optionID: option.id)
        } catch let failure as APIClientError {
          guard failure.statusCode == 409 else { throw failure }
          // Another device consuming the card leaves its local draft in place.
        }
      case .newChat(let title, let draft):
        guard let document = draft.draftUserMessage, document.isSupported else {
          selections[card.id] = nil
          throw ChatError.composerUnavailable
        }
        do {
          _ = try await commands.sendSuggestionPreset(
            .init(cardID: card.id, optionID: option.id, title: title), document: document,
            clientThreadID: attempt.newThreadID, clientEventID: attempt.messageID,
            chatThreadEventID: attempt.sortID)
        } catch APIClientError.http(409, _, "SUGGESTION_PRESET_UNAVAILABLE", _) {
          remove(card)
          refresh = true
          return
        } catch let failure as APIClientError {
          if let status = failure.statusCode, [400, 403, 404, 409, 422].contains(status) {
            // A rejected input leaves the card available for a new selection.
            selections[card.id] = nil
          }
          throw failure
        }
        try Task.checkCancellation()
        workspace?.requestRefresh(.threadList)
      case nil:
        throw ChatError.composerUnavailable
      }
      record(card)
      remove(card)
    }
    if refresh { await load() }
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
    guard case .suggestion(let suggestion) = card.content, let workspace else { return }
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
      editor.composer.canSend, editor.models.canSend, let workspace
    else { return }
    // Ending native editing commits marked text and lowers the keyboard before capturing the note.
    editor.composer.editor.dismissKeyboard()
    await perform {
      let draft = try card.directionDraft(note: editor.composer.value)
      let attempt = try beginSelection(
        card, optionID: "custom", direction: draft, models: editor.models)
      let target = editor.models.threadID
      let workflows = try await workspace.composerWorkflows.prepareUse(
        in: editor.composer.text,
        document: editor.composer.value.draftUserMessage)
      try Task.checkCancellation()
      editor.models.isSending = true
      defer { editor.models.isSending = false }
      try await send(draft, target: target, attempt: attempt)
      workspace.composerWorkflows.recordUse(workflows)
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
    let opened = await workspace.openChatLink(.thread(id: id, runID: nil))
    if !opened, !Task.isCancelled {
      error = workspace.chatLinkError ?? String(localized: "Couldn’t open this chat.")
      workspace.dismissChatLinkError()
    }
    return opened
  }

  private func beginSelection(
    _ card: ForYouCard, optionID: String, direction: ComposerDraft? = nil,
    preset: Preset? = nil,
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
      cardID: card.id, optionID: optionID, direction: direction, preset: preset,
      model: models.flatMap { $0.models.configuration == nil ? nil : $0.selection },
      effort: models?.requestedEffort, options: models?.connectors.submissionOptions,
      computerAccess: models?.connectors.currentComputerAccess)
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
    if destination == nil {
      let thread = try await commands.createThread(
        modelSelection: attempt.model,
        reasoningEffort: attempt.effort, composerOptions: attempt.options,
        clientThreadID: attempt.newThreadID)
      try Task.checkCancellation()
      workspace.list.insertCreated(thread)
      destination = thread.id
    }
    guard let destination else { throw ChatError.composerUnavailable }
    selections[attempt.cardID]?.threadID = destination
    _ = try await commands.send(
      threadID: destination, text: document.text,
      attachments: (draft.draftAttachments ?? []).map(\.attachment),
      document: document, clientEventID: attempt.messageID, chatThreadSortEventID: attempt.sortID,
      modelSelection: attempt.model, reasoningEffort: attempt.effort,
      computerAccess: attempt.computerAccess)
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
      deck.position = min(deck.position, max(0, deck.cards.count - 1))
    }
    selections[card.id] = nil
    workspace?.requestRefresh(.forYou)
  }

  private func perform(_ operation: () async throws -> Void) async {
    guard !busy, workspace?.isClosed == false else { return }
    updateDeck {
      $0.busy = true
      $0.error = nil
    }
    defer { busy = false }
    do {
      try await operation()
    } catch is CancellationError {} catch {
      self.error = error.localizedDescription
    }
  }
}

extension ForYouStore {
  enum NavigationState: Equatable {
    case empty, showingCard, busy
  }

  /// The visit's cards and the one in front, the load and action phases, the last failure and
  /// notice, the cards it settled, and the open direction composer, which compares by identity.
  struct Deck: Equatable {
    var cards: [ForYouCard] = []
    var position = 0
    var loaded = false
    var busy = false
    var error: String?
    var notice: Notice?
    var handled: [Handled] = []
    var direction: ForYouDirection?

    var current: ForYouCard? { cards.indices.contains(position) ? cards[position] : nil }

    var navigationState: NavigationState {
      if busy { return .busy }
      return cards.isEmpty ? .empty : .showingCard
    }

    static func == (lhs: Self, rhs: Self) -> Bool {
      lhs.cards == rhs.cards && lhs.position == rhs.position && lhs.loaded == rhs.loaded
        && lhs.busy == rhs.busy && lhs.error == rhs.error && lhs.notice == rhs.notice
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
  private(set) var busy: Bool {
    get { deck.busy }
    set { updateDeck { $0.busy = newValue } }
  }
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

import CCState
import ChatData
import ChatDomain
import Foundation

/// Owns the native approval and action cards of one conversation, keyed by the request they show,
/// so a recycled transcript row finds its loaded state instead of fetching it again. Every card
/// keeps its graph values in the workspace session Store.
@MainActor
final class ApprovalCardRegistry {
  private final class KeyBox<Key: Hashable>: NSObject {
    let key: Key
    init(_ key: Key) { self.key = key }
    override var hash: Int { key.hashValue }
    override func isEqual(_ object: Any?) -> Bool {
      (object as? KeyBox<Key>)?.key == key
    }
  }

  private final class WeakBox<Card: AnyObject> {
    weak var value: Card?
    init(_ value: Card) { self.value = value }
  }

  private enum LifecycleState { case inactive, active, closed }

  /// Reads are disposable. Drafts and active mutations survive cache eviction.
  @MainActor
  private struct RetainedCards<Key: Hashable, Card: AnyObject> {
    private let cache: NSCache<KeyBox<Key>, Card> = {
      let cache = NSCache<KeyBox<Key>, Card>()
      cache.countLimit = 64
      return cache
    }()
    private var live: [Key: WeakBox<Card>] = [:]
    private(set) var interactions: [Key: Card] = [:]

    mutating func resolve(
      _ key: Key, state: LifecycleState,
      make: () -> Card, activate: (Card) -> Void, close: (Card) -> Void
    ) -> Card {
      let box = KeyBox(key)
      if let existing = interactions[key] ?? cache.object(forKey: box) ?? live[key]?.value {
        return existing
      }
      live = live.filter { $0.value.value != nil }
      let card = make()
      switch state {
      case .closed:
        close(card)
      case .inactive:
        live[key] = WeakBox(card)
        cache.setObject(card, forKey: box)
      case .active:
        live[key] = WeakBox(card)
        cache.setObject(card, forKey: box)
        activate(card)
      }
      return card
    }

    mutating func retain(_ card: Card, for key: Key) {
      interactions[key] = card
    }

    mutating func release(_ key: Key) { interactions[key] = nil }

    mutating func forEachLive(_ body: (Card) -> Void) {
      live = live.filter { $0.value.value != nil }
      for card in live.values.compactMap(\.value) { body(card) }
    }

    mutating func liveCards() -> [Card] {
      live = live.filter { $0.value.value != nil }
      return live.values.compactMap(\.value)
    }

    mutating func closeAll(_ body: (Card) -> Void) {
      for card in live.values.compactMap(\.value) { body(card) }
      cache.removeAllObjects()
      live = [:]
      interactions = [:]
    }
  }

  private let client: APIClient
  private let graph: CCState.Store
  private let didContinue: @MainActor () async -> Void
  private let remoteDevices: RemoteDeviceResources?
  private let thread: ChatThread
  private let commands: ChatCommands
  private let sync: ChatSync
  private let didFail: @MainActor (Error) -> Void

  var stateStore: CCState.Store { graph }
  private let featureSwitches: Computed<WorkspaceFeatureSwitches.Confirmed>?
  private let gmailReviewEnabled: Computed<Bool>
  private let iconLifetime = CCState.State(true)
  private let iconTasks = LifecycleTasks()
  private final class ConfirmationIconRead {
    let value: Computed<Task<ChatConnectorConfirmationIcon?, Error>>
    init(_ value: Computed<Task<ChatConnectorConfirmationIcon?, Error>>) { self.value = value }
  }
  private let confirmationIcons = NSCache<NSString, ConfirmationIconRead>()
  private let gmailIcon: Computed<Task<ChatConnectorIcon?, Error>>
  private let outlookIcon: Computed<Task<ChatConnectorIcon?, Error>>
  private let persistedEventIDs: Computed<Set<String>>?
  private let inputReceipts: Computed<[String: ChatInputReceipt]>?
  // Every draft card of this conversation reads within one mailbox budget, matching Web.
  private let mailDraftReads = MailDraftReadLimit(maxConcurrent: 8)
  private var gmailAttachments = RetainedCards<ChatGmailAttachmentRequest, GmailAttachmentStore>()
  private var mailDrafts = RetainedCards<String, MailDraftCardStore>()
  private var mailDraftBatchLinks = RetainedCards<String, MailDraftBatchLinkStore>()
  private var mailDraftBatches = RetainedCards<String, MailDraftBatchStore>()
  private var computers = RetainedCards<
    ChatComputerAuthorizationAction, ComputerAuthorizationStore
  >()
  private var deviceApprovals =
    RetainedCards<ChatRemoteDeviceApprovalAction, RemoteDeviceApprovalStore>()
  private var browserSessions = RetainedCards<String, BrowserSessionStore>()
  private var browserUserActions = RetainedCards<
    ChatBrowserUserActionLink, BrowserUserActionStore
  >()
  private var bankingCards = RetainedCards<ChatBankingAction, BankingActionStore>()
  private var elicitations = RetainedCards<String, ElicitationStore>()
  private var walletCards = RetainedCards<ChatWalletAction, WalletActionStore>()
  private var subscriptionResets = RetainedCards<
    ChatSubscriptionResetAction, SubscriptionResetStore
  >()
  private var planUpgrades = RetainedCards<ChatPlanUpgradeAction, PlanUpgradeStore>()

  private var active = false
  private var closed = false

  init(
    thread: ChatThread, commands: ChatCommands, sync: ChatSync, graph: CCState.Store,
    featureSwitches: Computed<WorkspaceFeatureSwitches.Confirmed>? = nil,
    persistedEventIDs: Computed<Set<String>>? = nil,
    inputReceipts: Computed<[String: ChatInputReceipt]>? = nil,
    remoteDevices: RemoteDeviceResources? = nil,
    didFail: @escaping @MainActor (Error) -> Void,
    didContinue: @escaping @MainActor () async -> Void
  ) {
    self.thread = thread
    self.commands = commands
    self.sync = sync
    self.graph = graph
    self.remoteDevices = remoteDevices
    self.didFail = didFail
    self.client = commands.approvalClient
    let catalog = ChatComposerAccess(client: commands.approvalClient)
    self.didContinue = didContinue
    self.persistedEventIDs = persistedEventIDs
    self.inputReceipts = inputReceipts
    self.featureSwitches = featureSwitches
    gmailReviewEnabled = Computed { get in
      guard let featureSwitches else { return false }
      return try get(featureSwitches).switches?.isEnabled("_googleOAuthRemediation") == true
    }

    let lifetime = iconLifetime
    let tasks = iconTasks
    func mailIcon(_ slug: String) -> Computed<Task<ChatConnectorIcon?, Error>> {
      Self.iconRead(lifetime: lifetime, tasks: tasks) {
        try await catalog.catalogConnector(slug: slug).icon
      }
    }
    gmailIcon = mailIcon("gmail")
    outlookIcon = mailIcon("outlook-mail")
    confirmationIcons.countLimit = 64
  }

  // Recycled rows share reads within the conversation. Closing it cancels outstanding requests.
  private static func iconRead<Value: Sendable>(
    lifetime: CCState.State<Bool>, tasks: LifecycleTasks,
    load: @escaping @MainActor () async throws -> Value?
  ) -> Computed<Task<Value?, Error>> {
    Computed { get, options in
      guard try get(lifetime) else { throw CancellationError() }
      let signal = options.signal
      let task = Task<Value?, Error> { @MainActor in
        try Task.checkCancellation()
        let result = try await load()
        try Task.checkCancellation()
        try signal.checkCancellation()
        return result
      }
      tasks.track(task)
      signal.onCancel { task.cancel() }
      return task
    }
  }

  func confirmationIcon(_ id: String) -> Computed<Task<ChatConnectorConfirmationIcon?, Error>> {
    if let read = confirmationIcons.object(forKey: id as NSString) { return read.value }
    let catalog = ChatComposerAccess(client: client)
    let read = Self.iconRead(lifetime: iconLifetime, tasks: iconTasks) {
      try await catalog.confirmationIcon(attemptID: id)
    }
    confirmationIcons.setObject(ConfirmationIconRead(read), forKey: id as NSString)
    return read
  }

  var isBusy: Bool {
    mailDraftBatches.liveCards().contains(where: \.isWorking)
      || mailDrafts.liveCards().contains(where: \.isWorking)
      || !elicitations.interactions.isEmpty || !gmailAttachments.interactions.isEmpty
  }

  /// A reply from another device can settle a draft even while its row is offscreen.
  func reconcileElicitationDrafts() {
    for card in elicitations.interactions.values where card.current.submitted {
      card.confirmReceipt()
    }
  }

  func elicitation(_ form: ChatElicitation) -> ElicitationStore? {
    guard form.threadID == thread.id.lowercased() else { return nil }
    let key = form.requestID
    let card = elicitations.resolve(
      key, state: lifecycleState,
      make: {
        ElicitationStore(
          form: form, commands: commands, graph: graph, featureSwitches: featureSwitches,
          gmailIcon: gmailIcon,
          persistedEventIDs: persistedEventIDs, didFail: didFail, didContinue: didContinue,
          retain: { [weak self] card in self?.elicitations.retain(card, for: key) },
          release: { [weak self] in self?.elicitations.release(key) })
      },
      activate: { $0.activate() }, close: { $0.close() })
    // Member links carry a target, not a draft. JSON key order doesn't change that target.
    if form.requiresMemberConfirmation, card.form.requiresMemberConfirmation {
      return card.form.grant == form.grant ? card : nil
    }
    // One event ID cannot safely stand for two different prompts.
    return card.form == form ? card : nil
  }

  private var lifecycleState: LifecycleState {
    if closed { return .closed }
    return active ? .active : .inactive
  }

  func mailBatchIcon(for batch: ChatMailDraftBatch?) -> Computed<Task<ChatConnectorIcon?, Error>>? {
    guard let members = batch?.drafts, let provider = members.first?.provider,
      members.allSatisfy({ $0.provider == provider })
    else { return nil }
    switch provider {
    case "gmail": return gmailIcon
    case "outlook": return outlookIcon
    default: return nil
    }
  }

  func interruptGmailAttachments() {
    for card in gmailAttachments.liveCards() { card.interrupt() }
  }

  func gmailAttachment(_ request: ChatGmailAttachmentRequest, connectors: ConnectorActionStore)
    -> GmailAttachmentStore?
  {
    guard request.threadID == thread.id else { return nil }
    return gmailAttachments.resolve(
      request, state: lifecycleState,
      make: {
        GmailAttachmentStore(
          card: request, client: client, graph: graph, enabled: gmailReviewEnabled,
          connectors: connectors, didFail: didFail, didContinue: didContinue,
          retain: { [weak self] card in self?.gmailAttachments.retain(card, for: request) },
          release: { [weak self] in self?.gmailAttachments.release(request) })
      },
      activate: { $0.activate() }, close: { $0.deactivate() })
  }

  func mailDraft(_ id: String) -> MailDraftCardStore {
    let key = id.lowercased()
    return mailDrafts.resolve(
      key, state: lifecycleState,
      make: {
        MailDraftCardStore(
          id: key, client: client, readLimit: mailDraftReads, graph: graph, didFail: didFail,
          didBeginMutation: { [weak self] card in self?.mailDrafts.retain(card, for: key) },
          gmailReviewEnabled: gmailReviewEnabled)
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func mailDraftBatchLink(_ action: ChatMailDraftBatchAction) -> MailDraftBatchLinkStore {
    mailDraftBatchLinks.resolve(
      action.batchID, state: lifecycleState,
      make: {
        MailDraftBatchLinkStore(action: action, client: client, graph: graph, didFail: didFail)
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  /// A stored batch's members never change, so its first confirmed read builds the review.
  func mailDraftBatch(
    _ action: ChatMailDraftBatchAction, batch: ChatMailDraftBatch
  ) -> MailDraftBatchStore {
    let key = action.batchID
    let memberIDs = Set(batch.drafts.map { $0.mailDraftId.lowercased() })
    let cards = batch.drafts.map { mailDraft($0.mailDraftId) }
    return mailDraftBatches.resolve(
      key, state: lifecycleState,
      make: {
        MailDraftBatchStore(
          action: action, title: batch.title, cards: cards, client: client, graph: graph,
          didFail: didFail,
          didBeginOperation: { [weak self] card in self?.mailDraftBatches.retain(card, for: key) },
          didEndOperation: { [weak self] in self?.mailDraftBatches.release(key) },
          didChangeBatch: { [weak self] in self?.invalidateMailBatchLinks(ids: memberIDs) })
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  private func invalidateMailBatchLinks(ids: Set<String>?) {
    guard !closed else { return }
    for link in mailDraftBatchLinks.liveCards() { link.invalidate(ids: ids) }
  }

  /// Existing live per-ID resources only: an event never registers arbitrary draft IDs.
  func refreshMailDrafts(ids: Set<String>? = nil) async {
    guard !closed else { return }
    let normalized = ids.map { Set($0.map { $0.lowercased() }) }
    invalidateMailBatchLinks(ids: normalized)
    let cards = mailDrafts.liveCards().filter {
      $0.isActive && ($0.hasDemand || $0.hasReview)
        && (normalized == nil || normalized?.contains($0.id) == true)
    }
    await withTaskGroup(of: Void.self) { group in
      for card in cards { group.addTask { await card.invalidate() } }
    }
  }

  func computer(_ action: ChatComputerAuthorizationAction) -> ComputerAuthorizationStore {
    computers.resolve(
      action, state: lifecycleState,
      make: {
        ComputerAuthorizationStore(
          action: action, thread: thread, commands: commands, sync: sync, graph: graph,
          didFail: didFail, didContinue: didContinue,
          didRetainInteraction: { [weak self] card in self?.computers.retain(card, for: action) })
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func browserSession(_ action: ChatBrowserSessionAction) -> BrowserSessionStore {
    browserSessions.resolve(
      action.threadID, state: lifecycleState,
      make: {
        BrowserSessionStore(action: action, client: client, graph: graph, didFail: didFail)
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func browserUserAction(_ link: ChatBrowserUserActionLink) -> BrowserUserActionStore {
    browserUserActions.resolve(
      link, state: lifecycleState,
      make: {
        BrowserUserActionStore(
          link: link, thread: thread, commands: commands, client: client, graph: graph,
          didFail: didFail, didContinue: didContinue,
          didRetainInteraction: { [weak self] card in
            self?.browserUserActions.retain(card, for: link)
          })
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func banking(_ action: ChatBankingAction) -> BankingActionStore {
    bankingCards.resolve(
      action, state: lifecycleState,
      make: {
        BankingActionStore(
          action: action, thread: thread, commands: commands, client: client, graph: graph,
          didFail: didFail, didContinue: didContinue,
          didRetainInteraction: { [weak self] card in self?.bankingCards.retain(card, for: action) }
        )
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func wallet(_ action: ChatWalletAction) -> WalletActionStore {
    walletCards.resolve(
      action, state: lifecycleState,
      make: {
        WalletActionStore(
          action: action, thread: thread, commands: commands, client: client, graph: graph,
          didFail: didFail, didContinue: didContinue,
          didRetainInteraction: { [weak self] card in self?.walletCards.retain(card, for: action) })
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func subscriptionReset(_ action: ChatSubscriptionResetAction) -> SubscriptionResetStore {
    subscriptionResets.resolve(
      action, state: lifecycleState,
      make: {
        SubscriptionResetStore(action: action, client: client, graph: graph, didFail: didFail)
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func planUpgrade(_ action: ChatPlanUpgradeAction) -> PlanUpgradeStore {
    planUpgrades.resolve(
      action, state: lifecycleState,
      make: {
        PlanUpgradeStore(action: action, client: client, graph: graph, didFail: didFail)
      },
      activate: { $0.activate() }, close: { $0.close() })
  }

  func remoteDevice(_ action: ChatRemoteDeviceApprovalAction) -> RemoteDeviceApprovalStore? {
    guard !closed, let remoteDevices else { return nil }
    return deviceApprovals.resolve(
      action, state: lifecycleState,
      make: {
        RemoteDeviceApprovalStore(
          action: action, resources: remoteDevices, graph: graph, thread: thread,
          commands: commands, inputReceipts: inputReceipts,
          didContinue: didContinue, didFail: didFail,
          didInteract: { [weak self] card in self?.deviceApprovals.retain(card, for: action) })
      },
      activate: { $0.activate() }, close: { $0.deactivate() })
  }

  func activate() {
    guard !closed else { return }
    active = true
    deviceApprovals.forEachLive { $0.activate() }
    gmailAttachments.forEachLive { $0.activate() }
    mailDrafts.forEachLive { $0.activate() }
    mailDraftBatchLinks.forEachLive { $0.activate() }
    mailDraftBatches.forEachLive { $0.activate() }
    computers.forEachLive { $0.activate() }
    browserSessions.forEachLive { $0.activate() }
    browserUserActions.forEachLive { $0.activate() }
    bankingCards.forEachLive { $0.activate() }
    elicitations.forEachLive { $0.activate() }
    walletCards.forEachLive { $0.activate() }
    subscriptionResets.forEachLive { $0.activate() }
    planUpgrades.forEachLive { $0.activate() }
  }

  func deactivate() {
    active = false
    deviceApprovals.forEachLive { $0.deactivate() }
    mailDraftBatchLinks.forEachLive { $0.deactivate() }
    // A dismissed Gmail prompt can synchronously release its batch from interactions.
    for batch in mailDraftBatches.liveCards() { batch.deactivate() }
    for card in gmailAttachments.liveCards() { card.deactivate() }
    mailDrafts.forEachLive { $0.deactivate() }
    computers.forEachLive { $0.deactivate() }
    browserSessions.forEachLive { $0.deactivate() }
    browserUserActions.forEachLive { $0.deactivate() }
    bankingCards.forEachLive { $0.deactivate() }
    // Cancelling a preflight can release the card from interactions.
    for card in elicitations.liveCards() { card.deactivate() }
    walletCards.forEachLive { $0.deactivate() }
    subscriptionResets.forEachLive { $0.deactivate() }
    planUpgrades.forEachLive { $0.deactivate() }
  }

  func refreshComputers() async {
    guard !closed else { return }
    for card in computers.liveCards() { await card.refresh() }
    for card in browserSessions.liveCards() { await card.refresh() }
    for card in browserUserActions.liveCards() { await card.refresh() }
    for card in bankingCards.liveCards() { await card.refresh() }
    for card in walletCards.liveCards() { await card.refresh() }
  }

  func close() {
    guard !closed else { return }
    closed = true
    iconTasks.close()
    confirmationIcons.removeAllObjects()
    do { try graph.set(iconLifetime, false) } catch { didFail(error) }
    active = false
    deviceApprovals.closeAll { $0.deactivate() }
    mailDraftBatchLinks.closeAll { $0.close() }
    mailDraftBatches.closeAll { $0.close() }
    gmailAttachments.closeAll { $0.deactivate() }
    mailDrafts.closeAll { $0.close() }
    computers.closeAll { $0.close() }
    browserSessions.closeAll { $0.close() }
    browserUserActions.closeAll { $0.close() }
    bankingCards.closeAll { $0.close() }
    elicitations.closeAll { $0.close() }
    walletCards.closeAll { $0.close() }
    subscriptionResets.closeAll { $0.close() }
    planUpgrades.closeAll { $0.close() }
  }
}

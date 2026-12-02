import CCState
import ChatData
import ChatDomain
import Foundation

/// Presentation and local delivery state for one conversation in one workspace.
@MainActor
final class ConversationStore {
  var failureRecoveryActions: ConversationFailureRecovery { failureRecovery }
  private lazy var failureRecovery = ConversationFailureRecovery(
    conversation: self, commands: commands, graph: graph, lifecycleTasks: lifecycleTasks,
    detailOwner: { [weak self] in self?.detailOwner },
    refresh: { [weak self] in
      guard let self else { return }
      await refresh()
      await reading.waitForRefresh()
    },
    continueMessage: { [weak self] message in
      guard let self else { return }
      pending.append(message)
      reconcileProjection()
      await submit(message)
    }, didRequestNewChat: didRequestNewChat, didSettle: didSettle,
    didFail: { [weak self] in self?.report($0) })
  private lazy var liveOutput = ConversationLiveOutput(
    threadID: thread.id, lifecycleTasks: lifecycleTasks,
    isPersisted: { [weak self] in self?.isPersisted($0) == true },
    publish: { [weak self] in self?.projection.publishStream($0) })

  private lazy var reading = ConversationPresentation(
    conversation: self, projection: projection, sync: sync, commands: commands,
    reads: readResources, lifecycleTasks: lifecycleTasks, liveOutput: liveOutput,
    isClosed: { [weak self] in self?.closed != false }, isVisible: isVisible,
    didMarkRead: didMarkRead, didSettle: didSettle,
    confirmHistory: { [weak self] in self?.history = $0 },
    replacePending: { [weak self] in self?.pending = $0 },
    reconcileProjection: { [weak self] in self?.reconcileProjection() },
    clearStopIssue: { [weak self] in self?.updateDelivery { $0.stopIssue = nil } },
    cancelRecoverySend: { [weak self] in self?.sendTask?.cancel() },
    report: { [weak self] in self?.report($0) })

  private let lifecycleTasks: LifecycleTasks

  let modelSelection: ChatModelSelectionStore?
  let workflowSource: ComposerWorkflowSource?
  /// The chat's last confirmed metadata, kept in the workspace session's Store. The chat list
  /// confirms it through `WorkspaceStore`; `thread` reads and confirms it.
  private let threadState: CCState.State<ChatThread>
  var draft: String {
    get { composer.text }
    set { composer.text = newValue }
  }
  let composer: ComposerDraftStore
  var attachmentDraft: AttachmentDraftStore { composer.attachments }
  private let draftStorage: ChatDraftStorage?
  private let draftTarget: ChatDraftTarget
  lazy var connectorActions = ConnectorActionStore(
    service: commands.connectorActions, graph: graph, commands: commands, thread: thread,
    didContinue: { [weak self] in
      guard let self, !closed else { return }
      await modelSelection?.connectors.refresh()
      didSend()
      await refresh()
    }, didFail: didFail)
  lazy var attachmentViewer = MessageAttachmentStore(
    commands: commands, graph: graph, didFail: didFail)
  lazy var artifacts = MessageArtifactStore(
    service: commands.artifacts, webURL: webURL, markdown: messageMarkdown,
    graph: graph, didFail: didFail)
  // Confirmed input for delivery, Stop, read watermarks and the native render window.
  // Independent resource phases remain in their original Tasks, not in this snapshot.
  // Its values live in the workspace session's Store; views read `transcript`.
  private let projection: ConversationProjection
  /// What the transcript renders. ChatDetailView reads it through CCStateSwiftUI; the
  /// synchronous accessors below serve owner logic and actions, not view bodies.
  var transcript: Computed<ConversationProjection.Value> { projection.value }
  var pendingMessages: Computed<[PendingMessage]> { projection.pendingMessages }
  /// The synchronous value of `transcript`, for a render whose graph read has not resolved.
  var currentTranscript: ConversationProjection.Value { projection.currentValue }
  /// The workspace session's Store, which keeps this conversation's graph values.
  var graph: CCState.Store { projection.store }
  private(set) var history: ChatHistory? {
    get { projection.history }
    set {
      projection.confirmHistory(newValue)
      reconcileActivitySummary()
      reconcileRecommendedFollowup()
    }
  }

  var streamedOutputs: [StreamedOutput] { projection.streamed }
  /// Subscribes to a run's live output; set by the workspace, which owns the realtime client.
  var runOutput: ConversationLiveOutput.Subscribe?
  private(set) var pending: [PendingMessage] {
    get { projection.pending }
    set {
      projection.replacePending(newValue)
      persistPending()
      reconcileRecommendedFollowup()
    }
  }
  var messages: [ChatMessage] { projection.messages }
  var visibleItems: [ConversationItem] { reading.visibleItems }

  var visibleMessages: [ChatMessage] { visibleItems.compactMap(\.message) }
  var hasEarlierMessages: Bool { reading.hasEarlierMessages }

  var isLoadingEarlier: Bool { reading.isLoadingEarlier }

  var readingPosition: ConversationReadingPosition? { reading.readingPosition }

  var navigationRequest: NavigationRequest? { reading.navigationRequest }

  var isLoading: Bool { reading.isLoading }

  /// The delivery state, kept in the workspace session's Store. ChatDetailView reads it
  /// through CCStateSwiftUI; the accessors in the extension below serve owner logic,
  /// actions and tests.
  let delivery: Computed<Delivery>
  private let deliveryState = CCState.State(Delivery())

  private let didRequestNewChat: @MainActor () -> Void
  var readSyncError: String? { reading.readSyncError }

  var historySyncError: String? { reading.historySyncError }

  var syncError: String? { historySyncError ?? readSyncError }
  let webURL: URL
  let messageMarkdown: MessageMarkdownCache
  let measurements: ConversationMeasurementCache
  let activitySummary: ConversationActivitySummary
  /// The follow-up for the latest completed user input. ChatDetailView resolves its `value`.
  let recommendedFollowup: ConversationRecommendedFollowup
  let runUsage: ConversationRunUsageStore
  private var detailOwner: UUID? { reading.detailOwner }

  private let sync: ChatSync
  private let readResources: ConversationReadResources
  private let commands: ChatCommands
  private var quickShare: (id: UUID, task: Task<String, Error>)?
  lazy var sharing = ConversationSharing(
    client: commands.approvalClient, threadID: thread.id, webURL: webURL,
    lifecycleTasks: lifecycleTasks, history: { [weak self] in self?.history ?? .empty },
    didFail: didFail)

  func startSharing() {
    guard !closed else { return }
    quickShare?.task.cancel()
    composer.editor.dismissKeyboard()
    sharing.start()
  }

  func cancelSharing() {
    quickShare?.task.cancel()
    sharing.cancel()
  }

  /// Shares one answer together with the request that led to it, as the web does for a
  /// single message: the answer's event plus the user's prompts directly before its turn.
  func shareAnswer(_ messageID: String, audience: ChatShareAudience) async throws -> String {
    quickShare?.task.cancel()
    let id = UUID()
    let task = Task { @MainActor [sharing] in
      let link = try await sharing.singleAnswerLink(messageID, audience: audience)
      try Task.checkCancellation()
      return link.lastPathComponent
    }
    quickShare = (id, task)
    lifecycleTasks.track(task)
    defer { if quickShare?.id == id { quickShare = nil } }
    return try await task.value
  }

  lazy var approvals = ApprovalCardRegistry(
    thread: thread, commands: commands, sync: sync, graph: graph,
    featureSwitches: modelSelection?.models.featureSwitches,
    remoteDevices: modelSelection?.connectors.remoteDevices, didFail: didFail,
    didContinue: { [weak self] in
      guard let self, !closed else { return }
      await refresh()
    })
  lazy var permissionActions = PermissionActionRegistry(
    commands: commands, sync: sync, graph: graph, didFail: didFail,
    didContinue: { [weak self] in
      guard let self, !closed else { return }
      await refresh()
      didSend()
    })
  private let isVisible: @MainActor () -> Bool
  private let didMarkRead: @MainActor (Date?) -> Void
  private let didSend: @MainActor () -> Void
  private let didFail: @MainActor (Error) -> Void
  private let didSettle: @MainActor () -> Void
  private var sendTask: Task<Bool, Never>?
  private var stopTask: Task<Void, Never>?
  private var items: [ConversationItem] { projection.items }
  private var closed = false

  init(
    thread: ChatThread, sync: ChatSync, commands: ChatCommands, graph: CCState.Store,
    webURL: URL, messageMarkdown: MessageMarkdownCache,
    isVisible: @escaping @MainActor () -> Bool,
    didMarkRead: @escaping @MainActor (Date?) -> Void,
    didSend: @escaping @MainActor () -> Void,
    didFail: @escaping @MainActor (Error) -> Void,
    didSettle: @escaping @MainActor () -> Void,
    modelSelection: ChatModelSelectionStore? = nil,
    workflowSource: ComposerWorkflowSource? = nil,
    activitySleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    },
    draftRepository: ChatDraftRepository? = nil, draftStorage: ChatDraftStorage? = nil,
    voiceCapture: (any VoiceAudioCapture)? = nil,
    didSaveDraft: @escaping @MainActor (ComposerDraft) async -> Void = { _ in },
    measurementScope: ChatCacheScope? = nil,
    didRequestNewChat: @escaping @MainActor () -> Void = {},
    readRetrySleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    },
    lifecycleTasks: LifecycleTasks? = nil
  ) {
    let lifecycleTasks = lifecycleTasks ?? LifecycleTasks()
    self.lifecycleTasks = lifecycleTasks
    projection = ConversationProjection(store: graph)
    let deliveryState = deliveryState
    delivery = Computed { get in try get(deliveryState) }
    self.modelSelection = modelSelection
    self.workflowSource = workflowSource
    self.didRequestNewChat = didRequestNewChat
    readResources = ConversationReadResources(
      sync: sync, threadID: thread.id, graph: graph, sleep: readRetrySleep, didFail: didFail,
      lifecycleTasks: lifecycleTasks)
    self.runUsage = ConversationRunUsageStore(
      sync: sync, threadID: thread.id, graph: graph, didFail: didFail)
    self.activitySummary = ConversationActivitySummary(
      sync: sync, threadID: thread.id, graph: graph, didRequireUpgrade: didFail,
      sleep: activitySleep, lifecycleTasks: lifecycleTasks)
    recommendedFollowup = ConversationRecommendedFollowup(
      sync: sync, threadID: thread.id, graph: graph, didRequireUpgrade: didFail,
      lifecycleTasks: lifecycleTasks)
    threadState = CCState.State(thread)
    measurements = ConversationMeasurementCache(
      namespace: measurementScope.map {
        [$0.apiBaseURL.absoluteString, $0.userID, $0.workspaceID, thread.id]
      })
    self.draftStorage = draftStorage
    draftTarget = .thread(thread.id)
    composer = ComposerDraftStore(
      target: draftTarget, commands: commands, graph: graph,
      repository: draftRepository, storage: draftStorage, didFail: didFail,
      didSave: didSaveDraft, voiceCapture: voiceCapture,
      syncSleep: readRetrySleep, lifecycleTasks: lifecycleTasks)
    self.sync = sync
    self.commands = commands
    self.webURL = webURL
    self.messageMarkdown = messageMarkdown
    self.isVisible = isVisible
    self.didMarkRead = didMarkRead
    self.didSend = didSend
    self.didFail = didFail
    self.didSettle = didSettle
    do {
      var restored =
        try draftStorage?.load(draftTarget.pendingKey, as: [PendingMessage].self) ?? []
      for index in restored.indices { restored[index].needsRetry = true }
      projection.replacePending(restored)
      // Recovery inputs do not consume the composer; two absent documents are not an identity.
      if pending.contains(where: {
        $0.document != nil
          && $0.document?.trimmingWhitespace()
            == composer.value.draftUserMessage?.trimmingWhitespace()
      }) {
        composer.clear()
      }
      reconcileProjection()
    } catch { show(error) }
  }

  func restoreCached() async {
    await reading.restoreCached()
  }

  func refresh(waitForCurrent: Bool = false) async {
    await reading.refresh(waitForCurrent: waitForCurrent)
  }

  /// Revisit an indicator watermark without fetching history again. A resident
  /// refresh still owns its history/recovery confirmation before this decision.
  func reconcileReadState() async {
    await reading.reconcileReadState()
  }

  private func markVisibleDeliveryRead() async {
    await reading.markVisibleDeliveryRead()
  }

  func setAutomaticReadSuppressed(_ suppressed: Bool, resetReadWatermark: Bool = false) {
    reading.setAutomaticReadSuppressed(suppressed, resetReadWatermark: resetReadWatermark)
  }

  func quote(_ selection: ChatFeedbackSelection) {
    guard !closed, !needsUpgrade,
      let message = messages.first(where: { $0.id == selection.eventID }),
      message.text.utf16.elementsEqual(selection.text.utf16),
      message.role == .assistant, !message.isError
    else { return }
    composer.addFeedback(selection)
  }

  /// A first send carries the selection acknowledged by thread creation. It must not
  /// wait for the new detail view's independent metadata read to become sendable.
  func send(
    initialMessage: PendingMessage? = nil,
    initialSelection: ChatModelSelection? = nil, initialComputerAccess: ChatComputerAccess? = nil,
    willSend: (@MainActor (String) -> Void)? = nil
  ) async {
    guard composer.hasContent, composer.canSend, attachmentDraft.isReady,
      !isSending, !isRecoveringFailure, !closed, !needsUpgrade, !Task.isCancelled
    else { return }
    guard initialSelection != nil || modelSelection?.canSend != false else { return }
    let messageID = initialMessage?.id ?? UUID().uuidString.lowercased()
    willSend?(messageID)
    // Resigning can commit marked text. Capture the message after native editing ends.
    composer.editor.dismissKeyboard()
    let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
    var message =
      initialMessage
      ?? PendingMessage(
        id: messageID, text: text, createdAt: Date(),
        attachments: attachmentDraft.uploaded,
        document: composer.value.draftUserMessage?.trimmingWhitespace())
    if let initialSelection {
      message.modelSelection = initialSelection
      message.reasoningEffort = modelSelection?.models.configuration?.requestedEffort(
        for: initialSelection)
    } else if modelSelection?.models.configuration != nil {
      message.modelSelection = modelSelection?.selection
      message.reasoningEffort = modelSelection?.requestedEffort
    }
    message.computerAccess = initialComputerAccess
    pending.append(message)
    reconcileProjection()
    composer.clear()
    composer.requestSync()
    await submit(message)
  }

  func retry(_ message: PendingMessage) async {
    guard !isRecoveringFailure else { return }
    await refresh()
    // An existing refresh must finish reconciliation before an explicit resubmission.
    await reading.waitForRefresh()
    guard historySyncError == nil, pending.contains(where: { $0.id == message.id }) else { return }
    await submit(message)
  }

  private func submit(_ message: PendingMessage) async {
    guard sendTask == nil, !closed, !needsUpgrade, !Task.isCancelled else { return }
    updateDelivery { $0.isSending = true }
    modelSelection?.isSending = true
    let task = Task { [weak self] in
      guard let self else { return false }
      defer {
        updateDelivery { $0.isSending = false }
        modelSelection?.isSending = false
        sendTask = nil
        didSettle()
      }
      var submitted = false
      do {
        let workflowIDs =
          try await workflowSource?.prepareUse(
            in: message.text, document: message.document) ?? []
        submitted = true
        _ = try await commands.send(
          thread: thread, text: message.text, attachments: message.attachments,
          document: message.document,
          clientEventID: message.id, modelSelection: message.modelSelection,
          reasoningEffort: message.reasoningEffort, computerAccess: message.computerAccess)
        try Task.checkCancellation()
        guard !closed else { return false }
        workflowSource?.recordUse(workflowIDs)
        if let index = pending.firstIndex(where: { $0.id == message.id }) {
          pending[index].needsRetry = false
        }
        updateDelivery {
          $0.failures[message.id] = nil
          $0.error = nil
        }
        return true
      } catch {
        guard !closed else { return false }
        if let index = pending.firstIndex(where: { $0.id == message.id }) {
          pending[index].needsRetry = true
        }
        let status = (error as? APIClientError)?.statusCode
        let failure: DeliveryFailure
        if !submitted
          || status.map({ (400..<500).contains($0) && ![408, 409].contains($0) }) == true
        {
          failure = .notSent(
            String(localized: "Message not sent. ") + ChatRequestFailure.message(for: error))
        } else {
          failure = .unconfirmed
        }
        updateDelivery { $0.failures[message.id] = failure }
        report(error)
        return false
      }
    }
    lifecycleTasks.track(task)
    sendTask = task
    // API acceptance ends sending. History can publish a failure card before its
    // read/mark-read work settles, and that card must already accept recovery.
    guard await task.value, !closed, !needsUpgrade, !Task.isCancelled else { return }
    await refresh()
    didSend()
  }

  func stop() async {
    guard stopTask == nil, !closed, !needsUpgrade, !Task.isCancelled,
      let current = projection.currentValue.history, current.canStop
    else { return }
    updateDelivery { $0.stopIssue = nil }
    let runEvents = Dictionary(
      uniqueKeysWithValues: current.activeRunIDs.map { ($0, UUID().uuidString.lowercased()) })
    let queuedRevocations = current.queuedEventIDs.map {
      (eventID: $0, clientEventID: UUID().uuidString.lowercased())
    }
    let queuedEvents = Dictionary(
      uniqueKeysWithValues: queuedRevocations.map { ($0.eventID, $0.clientEventID) })
    projection.stopWork(runs: runEvents, queued: queuedEvents)
    reconcileActivitySummary()
    reconcileProjection()
    let task = Task { [weak self] in
      guard let self else { return }
      defer {
        stopTask = nil
        didSettle()
      }
      do {
        if !queuedRevocations.isEmpty {
          try await commands.revoke(threadID: thread.id, events: queuedRevocations)
          try Task.checkCancellation()
          guard !closed else { return }
        }
        if !runEvents.isEmpty {
          try await commands.interrupt(threadID: thread.id, events: runEvents)
          try Task.checkCancellation()
          guard !closed else { return }
        }
        await refresh()
      } catch is CancellationError {
      } catch {
        guard !closed, !Task.isCancelled else { return }
        updateDelivery { $0.stopIssue = String(localized: "Stopping has not been confirmed.") }
        report(error)
        await refresh()
      }
    }
    lifecycleTasks.track(task)
    stopTask = task
    await task.value
  }

  func setDetailVisible(_ visible: Bool, owner: UUID) {
    reading.setDetailVisible(visible, owner: owner)
  }

  func reconcileVisibility(suspendHiddenVoice: Bool = true) {
    if suspendHiddenVoice, !isVisible() { composer.voice?.suspend() }
    reading.reconcileVisibility()
  }

  private func isPersisted(_ eventID: String) -> Bool {
    history?.persistedEventIDs.contains(eventID) == true
      || history?.messages.contains(where: { $0.id.lowercased() == eventID }) == true
  }

  func close(discardingDraft: Bool = false) {
    quickShare?.task.cancel()
    sharing.close()
    closed = true
    liveOutput.close()
    activitySummary.close()
    recommendedFollowup.close()
    runUsage.close()
    modelSelection?.close()
    cancelRefresh()
    readResources.close()
    if discardingDraft { projection.replacePending([]) }
    projection.close()
    sendTask?.cancel()
    stopTask?.cancel()
    reading.close()
    failureRecovery.close()
    measurements.clear()
    composer.close(discardingDraft: discardingDraft)
    attachmentViewer.close()
    artifacts.close()
    connectorActions.close()
    permissionActions.close()
    approvals.close()
  }

  func cancelRefresh() {
    reading.cancelRefresh()
  }

  func artifactGroup(for messageID: String) -> MessageArtifactGroup? {
    return reading.artifactGroup(for: messageID)
  }

  func rememberReadingPosition(_ position: ConversationReadingPosition?) {
    reading.rememberReadingPosition(position)
  }

  /// A run link lands on its original input, matching the PWA's run anchor.
  @discardableResult
  func revealRun(_ id: String) -> Bool {
    return reading.revealRun(id)
  }

  func earlierWindowMessages() -> [ChatMessage] {
    return reading.earlierWindowMessages()
  }

  func loadEarlierMessages() async {
    await reading.loadEarlierMessages()
  }

  func resetRenderWindowToLatest() {
    reading.resetRenderWindowToLatest()
  }

  func preserveRenderWindow() {
    reading.preserveRenderWindow()
  }

  // Release without changing coordinates during cancellation or a native keyboard animation.
  // The next projection update can advance the boundary, unless history reading has resumed.
  func releaseRenderWindow() {
    reading.releaseRenderWindow()
  }

  func toggleWorkHistory(_ sectionID: String) {
    guard !closed else { return }
    projection.toggleWorkHistory(sectionID)
    reconcileProjection()
  }

  /// Hand a derived projection to the native window after confirmed business changes.
  private func reconcileProjection() {
    let pendingIDs = Set(pending.map(\.id))
    updateDelivery { $0.failures = $0.failures.filter { pendingIDs.contains($0.key) } }
    failureRecovery.requestFailureAccounts()
    reading.reconcileWindow()
  }

  private func persistPending() {
    guard !closed else { return }
    do { try draftStorage?.save(pending, key: draftTarget.pendingKey) } catch { show(error) }
  }

  private func show(_ failure: Error) {
    guard !closed else { return }
    let message = failure.localizedDescription
    updateDelivery { $0.error = message }
    report(failure)
  }

  private func report(_ failure: Error) {
    guard !closed else { return }
    let needsUpgrade = (failure as? APIClientError)?.statusCode == 426
    updateDelivery { $0.needsUpgrade = needsUpgrade }
    didFail(failure)
  }
}

extension ConversationStore {
  var canRelease: Bool {
    (!composer.hasContent || composer.isDurable) && composer.voice?.isWorking != true
      && pending.isEmpty
      && modelSelection?.isBusy != true
      && !isLoading && !isSending && stopTask == nil && !isLoadingEarlier
      && !isRecoveringFailure && !permissionActions.isBusy && !approvals.isBusy
      && history?.executionState.isActive != true
  }

  /// Delivery state that views read: a send in flight, a Stop that was not
  /// confirmed, the last failure, an upgrade requirement, and each pending message's failure.
  struct Delivery: Equatable {
    var isSending = false
    var stopIssue: String?
    var error: String?
    var needsUpgrade = false
    var failures: [String: DeliveryFailure] = [:]
  }

  var currentDelivery: Delivery {
    do { return try graph.get(deliveryState) } catch {
      preconditionFailure("Cannot read the conversation delivery graph: \(error)")
    }
  }
  var isSending: Bool { currentDelivery.isSending }
  var stopIssue: String? { currentDelivery.stopIssue }
  var error: String? { currentDelivery.error }
  var needsUpgrade: Bool { currentDelivery.needsUpgrade }
  var deliveryFailures: [String: DeliveryFailure] { currentDelivery.failures }

  /// Replaces the delivery state.
  fileprivate func updateDelivery(_ mutation: (inout Delivery) -> Void) {
    let previous = currentDelivery
    var next = previous
    mutation(&next)
    guard next != previous else { return }
    do { try graph.set(deliveryState, next) } catch {
      preconditionFailure("Cannot update the conversation delivery graph: \(error)")
    }
  }
}

extension ConversationStore {
  var thread: ChatThread {
    get {
      // A synchronous local business value, not a network or persistence boundary.
      do { return try graph.get(threadState) } catch {
        preconditionFailure("Cannot read the confirmed chat: \(error)")
      }
    }
    set {
      let previous = thread
      guard newValue != previous else { return }
      do { try graph.set(threadState, newValue) } catch {
        preconditionFailure("Cannot confirm the chat: \(error)")
      }
      if ChatModelSelection(thread: previous) != ChatModelSelection(thread: newValue) {
        modelSelection?.apply(thread: newValue, replacing: previous)
      }
    }
  }

  /// The render window, kept in the workspace session's Store. ChatDetailView reads it,
  /// `navigation` and `loadsEarlier` through CCStateSwiftUI; the synchronous accessors in the
  /// class serve owner logic, the scroll coordinator's actions and tests.
  var window: Computed<ConversationPresentation.Window> { reading.window }
  /// The remembered reading row and the latest explicit reveal.
  var navigation: Computed<ConversationPresentation.Navigation> { reading.navigation }
  /// Whether earlier groups are being prepared for the render window.
  var loadsEarlier: Computed<Bool> { reading.loadsEarlier }
  /// The synchronous values of `window` and `navigation`, for a render whose graph read has
  /// not resolved.
  var currentWindow: ConversationPresentation.Window { reading.currentWindow }
  var currentNavigation: ConversationPresentation.Navigation { reading.currentNavigation }
  /// History and read-mark synchronization, kept in the workspace session's Store.
  var syncStatus: Computed<ConversationPresentation.SyncStatus> { reading.syncStatus }
  var currentSyncStatus: ConversationPresentation.SyncStatus { reading.currentSyncStatus }
}

extension ConversationStore {
  func reconcileActivitySummary() {
    reading.reconcileActivitySummary()
  }

  /// Confirmed history and pending input select the follow-up key; the read itself stays lazy.
  fileprivate func reconcileRecommendedFollowup() {
    recommendedFollowup.demand(projection.currentValue.followupKey)
  }
}

import CCState
import ChatData
import ChatDomain
import Foundation
import OSLog
import SwiftUI

/// One immutable network/cache scope, with independently observed feature state.
@MainActor
final class WorkspaceStore {
  var navigationActions: WorkspaceChatActions { navigation }
  var residentConversations: WorkspaceConversations { conversations }

  private lazy var synchronization = WorkspaceSynchronization(
    workspace: self, client: client, resources: resources,
    list: list, projects: projects, modelStore: modelStore, conversations: conversations,
    modelBootstrap: modelBootstrap, projectBootstrap: projectBootstrap,
    indicatorsBootstrap: indicatorsBootstrap, createRealtime: createRealtime,
    lifecycleTasks: lifecycleTasks, conversationLimit: conversationLimit,
    didRestoreSidebar: { [weak self] in self?.hasRestoredSidebar = true },
    notificationRevision: { [weak self] in self?.notificationReadRevision ?? 0 },
    notificationChanged: { [weak self] in self?.notificationReadStateChanged() },
    didFail: { [weak self] in self?.handle($0) })

  private let lifecycleTasks: LifecycleTasks
  private lazy var conversations = WorkspaceConversations(
    sync: sync, limit: conversationLimit, lifecycleTasks: lifecycleTasks, markdown: messageMarkdown,
    sleep: historyWarmingSleep, threads: { [weak self] in self?.list.threads ?? [] },
    isProtected: { [weak self] in self?.selectedThreadID == $0 || self?.chatLinkThreadID == $0 },
    canWarm: { [weak self] in
      guard let self else { return false }
      return !closed && !needsUpgrade && !refreshSuspended
    }, generation: { [weak self] in self?.refreshGeneration },
    didRelease: { [weak self] in self?.sidebarDrafts.noteReleased($0, hasDraft: $1) },
    didFail: { [weak self] in self?.handle($0) })
  private lazy var navigation = WorkspaceChatActions(
    workspace: self, client: client, sync: sync, commands: commands, lifecycleTasks: lifecycleTasks,
    didSelect: { [weak self] in self?.presentChat($0) },
    didFinishOpening: { [weak self] in self?.conversations.requestPrune() },
    isResident: { [weak self] in self?.conversations[$0] != nil },
    didFail: { [weak self] in self?.handle($0) })
  private let client: APIClient
  private let sync: ChatSync
  private let projectDisclosure: ProjectDisclosureStorage?
  private let resources: WorkspaceResources
  private let modelBootstrap: WorkspaceReadBootstrap?
  private let projectBootstrap: WorkspaceReadBootstrap?
  private let indicatorsBootstrap: WorkspaceReadBootstrap?
  private let createRealtime: RealtimeService.ClientFactory?
  private let commands: ChatCommands
  private let conversationLimit: Int
  private let readRetrySleep: @Sendable (Duration) async throws -> Void
  /// The account's answer about sharing with AI services, kept in the session graph. Tests and
  /// previews have none and share freely.
  let aiDataSharingConsent: AIDataSharingConsent?
  private let historyWarmingSleep: @Sendable (Duration) async throws -> Void
  private let didRefreshReadState: @MainActor () -> Void
  // Change detection for synchronization, not presentation.
  private var notificationReadState: [String: WorkspaceNotificationReadState]?
  private var notificationReadRevision = 0
  let webURL: URL
  let messageMarkdown: MessageMarkdownCache
  lazy var forYou = ForYouStore(
    workspace: self, resources: resources, feed: ForYouFeed(client: client), commands: commands)
  var settingsResources: WorkspaceResources { resources }
  /// The session's graph. The workspace root provides it to every workspace view.
  var graph: CCState.Store { resources.store }
  /// The workspace's own status, kept in the workspace session's Store. Views resolve it; the
  /// accessors serve owner logic, actions and tests.
  let shellValue: Computed<Shell>
  /// The part of the status that chat actions depend on, so their views re-render only when it
  /// changes.
  let actionStatusValue: Computed<ActionStatus>
  private let shellState: CCState.State<Shell>
  let sidebarInteraction = SidebarInteraction()
  private var chatLinkThreadID: String? { navigation.openingThreadID }
  private let selectedThread = CCState.State<String?>(nil)
  private let selectThread: Command<Void, (String?, ConversationStore?)>
  /// The selected chat's ID, kept in the workspace session's Store. Views read it through
  /// CCStateSwiftUI; `selectedThreadID` serves owner logic, actions and tests.
  let selectedThreadValue: Computed<String?>
  /// The selected chat's resident owner, kept next to the selection. Views resolve it;
  /// `selectedConversation` serves owner logic and tests.
  let selectedConversationValue: Computed<ConversationStore?>
  private let selectedConversationState = CCState.State<ConversationStore?>(
    nil, equals: { $0 === $1 })
  var selectedThreadID: String? {
    get {
      do { return try resources.store.get(selectedThread) } catch {
        preconditionFailure("Cannot read workspace selection: \(error)")
      }
    }
    set {
      if sidebarInteraction.showsChat, selectedThreadID != newValue {
        sidebarInteraction.beginVisit()
      }
      let previous = selectedConversation
      let next = newValue.flatMap { conversation(for: $0) }
      do { try resources.store.set(selectThread, (newValue, next)) } catch {
        preconditionFailure("Cannot update workspace selection: \(error)")
      }
      previous?.reconcileVisibility()
      selectedConversation?.reconcileVisibility()
    }
  }
  private let draftStorage: ChatDraftStorage?
  private let voiceCapture: (@MainActor (ChatDraftTarget) -> any VoiceAudioCapture)?
  private let measurementScope: ChatCacheScope?
  private let draftRepository: ChatDraftRepository?
  private var composerSyncTask: Task<Void, Never>?
  private var unverifiedDraftThreads = Set<String>()
  private lazy var sidebarDrafts = SidebarDraftStore(
    resources: resources, lifecycleTasks: lifecycleTasks,
    didFail: { [weak self] in self?.handle($0) })
  var connectionStatus: RealtimeConnectionStatus { synchronization.connectionStatus }

  var synchronizationState: ChatSynchronizationState? {
    synchronizationState(
      selected: selectedConversation?.currentSyncStatus, listSyncError: list.syncError)
  }

  /// The chat list's sync status, given the selected chat's synchronization, which the banner
  /// resolves from the session graph.
  func synchronizationState(
    selected: ConversationPresentation.SyncStatus?, listSyncError: String?
  ) -> ChatSynchronizationState? {
    guard !closed else { return nil }
    if selected?.isLoading == true { return .updating }
    if listSyncError != nil || selected?.error != nil {
      return .updateFailed
    }
    // Realtime only invalidates durable reads and recovers silently, as on Web and Android.
    return nil
  }

  func retrySynchronization() async {
    guard !closed, !needsUpgrade, !Task.isCancelled else { return }
    realtime?.retry()
    do { try resources.retrySidebarDrafts() } catch { handle(error) }
    async let drafts: Void = activateDrafts()
    await refresh()
    await drafts
  }

  lazy var modelStore = ChatModelStore(
    client: client, webURL: webURL, resources: resources, readRetrySleep: readRetrySleep,
    didFail: { [weak self] in self?.handle($0) })
  lazy var composerWorkflows = ComposerWorkflowSource(
    client: client, storage: draftStorage, didFail: { [weak self] in self?.handle($0) })
  lazy var newModelSelection = ChatModelSelectionStore(
    models: modelStore, lifecycleTasks: lifecycleTasks)
  lazy var search = ChatSearchStore(
    sync: sync, graph: resources.store, didFail: { [weak self] in self?.handle($0) })
  /// Previews of results opened from workspace search, which belong to no chat.
  lazy var searchArtifacts = MessageArtifactStore(
    service: commands.artifacts, webURL: webURL, markdown: messageMarkdown,
    graph: resources.store, didFail: { [weak self] in self?.handle($0) })

  lazy var list = ThreadListStore(
    client: client, sync: sync, commands: commands, resources: resources,
    didRefresh: { [weak self] in self?.applyThreads($0) },
    didFail: { [weak self] in self?.handle($0) },
    didDelete: { [weak self] in self?.discardDeletedThread($0) ?? false },
    confirmAbsences: { [weak self] in await self?.confirmAbsences($0) ?? [] },
    didChangeReadState: { [weak self] in self?.notificationReadStateChanged() },
    readRetrySleep: readRetrySleep, indicatorsBootstrap: indicatorsBootstrap,
    lifecycleTasks: lifecycleTasks)
  lazy var projects = ChatProjectStore(
    client: client, resources: resources, sync: sync, disclosure: projectDisclosure,
    didFail: { [weak self] in self?.handle($0) },
    didChangeMembership: { [weak self] in await self?.list.refresh(waitForCurrent: true) },
    lifecycleTasks: lifecycleTasks)
  lazy var sidebar = ChatSidebarStore(
    store: resources.store, threads: list.threadsValue,
    projects: projects.confirmedValue,
    didChangeFilter: { [weak self] in
      guard let self, sidebarInteraction.isOpen else { return }
      sidebarInteraction.beginVisit()
    })
  private var realtime: RealtimeService? { synchronization.realtime }

  private var refreshGeneration: UUID { synchronization.refreshGeneration }

  private var refreshSuspended: Bool { synchronization.refreshSuspended }

  private var creationTask: Task<ChatThread?, Never>?
  private var closed = false
  var isClosed: Bool { closed }
  var currentScenePhase: ScenePhase { synchronization.scenePhase }
  var sessionLifecycleTasks: LifecycleTasks { lifecycleTasks }
  private var isForeground: Bool { synchronization.isForeground }

  func makeVoiceCapture(for target: ChatDraftTarget) -> (any VoiceAudioCapture)? {
    voiceCapture?(target)
  }

  init(
    client: APIClient, webURL: URL, cache: ChatCache? = nil, conversationLimit: Int = 8,
    sharedSync: ChatSync? = nil, draftStorage: ChatDraftStorage? = nil,
    projectDisclosure: ProjectDisclosureStorage? = nil,
    measurementScope: ChatCacheScope? = nil,
    voiceCapture: (@MainActor (ChatDraftTarget) -> any VoiceAudioCapture)? = nil,
    readRetrySleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    },
    historyWarmingSleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    },
    modelBootstrap: WorkspaceReadBootstrap? = nil,
    projectBootstrap: WorkspaceReadBootstrap? = nil,
    indicatorsBootstrap: WorkspaceReadBootstrap? = nil,
    createRealtime: RealtimeService.ClientFactory? = nil,
    aiDataSharing: AIDataSharingConsentStorage? = nil,
    didRefreshReadState: @escaping @MainActor () -> Void = {}
  ) {
    let lifecycleTasks = LifecycleTasks()
    self.lifecycleTasks = lifecycleTasks
    let selectedThread = selectedThread
    let selectedConversation = selectedConversationState
    // A deep link may select an ID before its row arrives. Never pair it with the old owner.
    selectThread = Command { context, selection in
      try context.set(selectedThread, selection.0)
      try context.set(selectedConversation, selection.1)
    }
    selectedThreadValue = Computed { get in try get(selectedThread) }
    selectedConversationValue = Computed(
      equals: { $0 === $1 }, { get in try get(selectedConversation) })
    self.client = client
    let sync = sharedSync ?? ChatSync(client: client, cache: cache)
    self.sync = sync
    self.modelBootstrap = modelBootstrap
    self.projectBootstrap = projectBootstrap
    self.indicatorsBootstrap = indicatorsBootstrap
    self.createRealtime = createRealtime
    resources = WorkspaceResources(
      client: client, sync: sync, sleep: readRetrySleep, modelBootstrap: modelBootstrap,
      projectBootstrap: projectBootstrap,
      lifecycleTasks: lifecycleTasks)
    self.readRetrySleep = readRetrySleep
    let graph = resources.store
    aiDataSharingConsent = aiDataSharing.map { AIDataSharingConsent(storage: $0, graph: graph) }
    self.historyWarmingSleep = historyWarmingSleep
    self.didRefreshReadState = didRefreshReadState
    self.draftStorage = draftStorage
    self.projectDisclosure = projectDisclosure
    self.measurementScope = measurementScope
    self.voiceCapture = voiceCapture
    draftRepository = draftStorage.map { _ in ChatDraftRepository(client: client) }
    let commands = ChatCommands(client: client, sync: sync)
    self.commands = commands
    self.webURL = webURL
    self.messageMarkdown = MessageMarkdownCache(baseURL: webURL)
    self.conversationLimit = max(0, conversationLimit)
    let composer = ComposerDraftStore(
      target: .unassigned, commands: commands, graph: resources.store, storage: draftStorage,
      didFail: { _ in }, lifecycleTasks: lifecycleTasks)
    let shellState = CCState.State(Shell(newComposer: composer))
    self.shellState = shellState
    shellValue = Computed { try $0(shellState) }
    actionStatusValue = Computed { get in try ActionStatus(get(shellState)) }
    composer.setScenePhase(.inactive)
    resources.featureSnapshot.didRequireUpgrade = { [weak self] in self?.handle($0) }
  }

  func start(userID: String, workspaceID: String) async {
    await synchronization.start(userID: userID, workspaceID: workspaceID)
  }

  /// The chats the API's list marks as having a draft, kept in the workspace session's Store.
  var listedDraftIDs: Computed<Set<String>> { sidebarDrafts.threadIDsValue }

  func conversation(for id: String) -> ConversationStore? {
    guard !closed, let thread = list.threads.first(where: { $0.id == id }) else { return nil }
    return conversations.retain(id) {
      let conversation = ConversationStore(
        thread: thread, sync: sync, commands: commands, graph: resources.store, webURL: webURL,
        messageMarkdown: messageMarkdown,
        isVisible: { [weak self] in
          self?.isForeground == true && self?.selectedThreadID == id
            && self?.sidebarInteraction.showsChat == true
        },
        didMarkRead: { [weak self] watermark in self?.list.markRead(id, through: watermark) },
        didSend: { [weak self] in self?.requestRefresh(.threadList) },
        didFail: { [weak self] in self?.handle($0) },
        didSettle: { [weak self] in self?.conversations.requestPrune() },
        modelSelection: ChatModelSelectionStore(
          models: modelStore, thread: thread, lifecycleTasks: lifecycleTasks),
        workflowSource: composerWorkflows,
        draftRepository: draftRepository, draftStorage: draftStorage,
        voiceCapture: voiceCapture?(.thread(id)),
        didSaveDraft: { [weak self] draft in await self?.sidebarDrafts.didSave(draft, threadID: id)
        },
        measurementScope: measurementScope,
        didRequestNewChat: { [weak self] in self?.startNewChat() },
        readRetrySleep: readRetrySleep, sharesContent: sharesContent,
        lifecycleTasks: lifecycleTasks)
      conversation.composer.setScenePhase(synchronization.scenePhase)
      conversation.runOutput = { [weak self] runID, handler in
        self?.realtime?.subscribeRunOutput(runID: runID, handler: handler)
      }
      return conversation
    }
  }

  @discardableResult
  func close() -> Task<Void, Never> {
    navigation.close()
    sidebarDrafts.close()
    closed = true
    sidebar.close()
    synchronization.cancelRefresh()
    creationTask?.cancel()
    newChatSubmission?.close()
    newChatSubmission = nil
    forYou.closeDirection()
    conversations.close()
    modelStore.close()
    composerWorkflows.close()
    newModelSelection.close()
    list.close()
    indicatorsBootstrap?.close()
    projects.close()
    resources.close()
    search.close()
    searchArtifacts.close()
    synchronization.stopRealtime()
    messageMarkdown.clear()
    composerSyncTask?.cancel()
    newComposer.close()
    commands.closeFileCache()
    let work = lifecycleTasks.close()
    let disclosure = projectDisclosure
    let consent = aiDataSharingConsent?.close()
    return Task {
      await work.value
      await disclosure?.close().value
      await consent?.value
    }
  }

  func setPhase(_ phase: ScenePhase) {
    synchronization.setPhase(phase)
  }

  func readWorkspaceDraft() async -> ComposerDraftStore.LocalRead {
    guard !closed, !workspaceComposerReady, let draftStorage else { return .success(nil) }
    return await ComposerDraftStore.readWorkspaceDraft(from: draftStorage)
  }

  func prepareWorkspaceComposer(restoring localDraft: ComposerDraftStore.LocalRead) {
    guard !closed, !workspaceComposerReady, !Task.isCancelled else { return }
    composerSyncTask?.cancel()
    let previous = newComposer
    let composer = ComposerDraftStore(
      target: .workspace, commands: commands, graph: resources.store,
      repository: draftRepository, storage: draftStorage, localDraft: localDraft,
      didFail: { [weak self] in self?.handle($0) }, voiceCapture: voiceCapture?(.workspace),
      syncSleep: readRetrySleep, lifecycleTasks: lifecycleTasks)
    // Preserve input entered before the workspace composer was prepared.
    if !isCreating && previous.hasContent {
      previous.move(to: composer)
    }
    if !isCreating { previous.close() }
    // Readiness and the composer it opens publish together.
    updateShell {
      $0.isComposerReady = true
      $0.newComposer = composer
    }
    composer.setScenePhase(synchronization.scenePhase)
    composerSyncTask = Task { await composer.synchronize() }
    if let composerSyncTask { lifecycleTasks.track(composerSyncTask) }
  }

  func requestRefresh(_ invalidation: ChatInvalidation = .reconnected) {
    synchronization.requestRefresh(invalidation)
  }

  @discardableResult
  func resumePendingRefresh() -> Task<Void, Never>? {
    return synchronization.resumePendingRefresh()
  }

  /// Awaitable refresh boundary used by manual refresh and deterministic HTTP tests.
  func refresh(_ batch: Set<ChatInvalidation> = [.reconnected]) async {
    await synchronization.refresh(batch)
  }

  private func presentChat(_ thread: ChatThread) {
    let id = thread.id
    let reselected = selectedThreadID == id
    if !reselected, newChatSubmission?.isReadyForConversation == true {
      newChatSubmission?.close()
      newChatSubmission = nil
    }
    selectedThreadID = id
    selectedConversation?.setAutomaticReadSuppressed(false, resetReadWatermark: true)
    if reselected { requestRefresh(.history(threadID: id)) }
  }

  func startNewChat(projectID: String? = nil) {
    guard !isCreating, !needsUpgrade, !closed else { return }
    newChatSubmission?.close()
    newChatSubmission = nil
    navigation.cancelOpening()
    selectedThreadID = nil
    newChatProjectID = projectID
    newComposer.requestSync()
    newModelSelection.resetNewChat()
    error = nil
  }

  func removeNewChatProject() { newChatProjectID = nil }

  var canOpenNewChatFromSystem: Bool { canOpenNewChatFromSystem(shell) }

  @discardableResult
  func createChat(composerOptions: ChatComposerOptions? = nil) async
    -> ChatThread?
  {
    guard creationTask == nil, !needsUpgrade, !closed, !Task.isCancelled else { return nil }
    guard newModelSelection.canSend else { return nil }
    let selection = modelStore.configuration.map { _ in
      newModelSelection.captureNewChatSelection()
    }
    let effort = newModelSelection.requestedEffort
    let projectID = newChatProjectID
    newModelSelection.isSending = true
    isCreating = true
    let task = Task<ChatThread?, Never> { [weak self] in
      guard let self else { return nil }
      defer {
        isCreating = false
        newModelSelection.isSending = false
        creationTask = nil
      }
      do {
        let thread = try await commands.createThread(
          modelSelection: selection, reasoningEffort: effort,
          composerOptions: composerOptions, projectID: projectID)
        try Task.checkCancellation()
        guard !closed else { return nil }
        list.insertCreated(thread)
        selectedThreadID = thread.id
        error = nil
        return thread
      } catch is CancellationError {
      } catch {
        guard !closed else { return nil }
        self.error = error.localizedDescription
        handle(error)
      }
      return nil
    }
    lifecycleTasks.track(task)
    creationTask = task
    return await task.value
  }

  func sendNewChat(
    sendTransition: ConversationSendTransition? = nil, reduceMotion: Bool = false
  ) async {
    let sourceComposer = newComposer
    defer {
      if sourceComposer !== newComposer {
        if !closed, sourceComposer.hasContent {
          sourceComposer.move(to: newComposer)
          newComposer.requestSync()
        }
        sourceComposer.close()
      }
    }
    let wasAwaitingComposer = !workspaceComposerReady
    guard sourceComposer.hasContent, sourceComposer.canSend, newAttachmentDraft.isReady,
      selectedThreadID == nil, !isCreating, !needsUpgrade, !closed, !Task.isCancelled,
      newModelSelection.canSend
    else {
      return
    }
    let options = newModelSelection.connectors.submissionOptions
    let messageID = UUID().uuidString.lowercased()
    let transition = sendTransition ?? ConversationSendTransition()
    if sendTransition != nil, !reduceMotion, sourceComposer.attachments.items.isEmpty,
      sourceComposer.document.parts.allSatisfy({ $0["type"]?.string == "text" }),
      sourceComposer.editor.view?.markedTextRange == nil
    {
      transition.beginFirstMessage(messageID: messageID, sourceView: sourceComposer.editor.view)
    }
    // Commit marked text and present the first message before the creation request suspends.
    sourceComposer.editor.dismissKeyboard()
    let submission = NewChatSubmission(
      message: ConversationStore.PendingMessage(
        id: messageID,
        text: sourceComposer.text.trimmingCharacters(in: .whitespacesAndNewlines),
        createdAt: .now, attachments: sourceComposer.attachments.uploaded,
        document: sourceComposer.value.draftUserMessage?.trimmingWhitespace()),
      composer: ComposerDraftStore(
        target: .unassigned, commands: commands, graph: resources.store, didFail: { _ in }),
      viewer: MessageAttachmentStore(
        commands: commands, graph: resources.store, didFail: { [weak self] in self?.handle($0) }),
      transition: transition)
    newChatSubmission = submission
    defer {
      if newChatSubmission?.message.id == submission.message.id { newChatSubmission = nil }
      submission.close()
    }
    guard let created = await createChat(composerOptions: options),
      !closed,
      let conversation = conversation(for: created.id)
    else { return }
    newModelSelection.connectors.consumeNewChatOptions()
    let submittedDraft = wasAwaitingComposer ? newComposer : sourceComposer
    submittedDraft.beginDraftSubmission()
    sourceComposer.move(to: conversation.composer)
    if wasAwaitingComposer && newComposer !== sourceComposer {
      newComposer.clear()
      newComposer.requestSync()
    }
    sourceComposer.requestSync()
    await conversation.send(
      initialMessage: submission.message,
      initialComputerAccess: options.computerAccess,
      sourceDraft: submittedDraft,
      willSend: { [weak self] id in
        guard let submission = self?.newChatSubmission, submission.message.id == id else { return }
        submission.isReadyForConversation = true
      })
    if sendTransition != nil { await submission.waitUntilPresented() }
  }

  private func applyThreads(_ threads: [ChatThread]) {
    guard !closed else { return }
    let state = WorkspaceNotificationReadState.snapshot(threads)
    let changed = notificationReadState.map { $0 != state } ?? false
    notificationReadState = state
    if changed { notificationReadStateChanged() }
    for thread in threads { conversations[thread.id]?.thread = thread }
    // A shared snapshot can omit an open chat before its parent check finishes.
    if let selectedThreadID {
      if threads.contains(where: { $0.id == selectedThreadID }) {
        selectedConversation = conversation(for: selectedThreadID)
      } else if !list.awaitsParentCheck(selectedThreadID)
        && !unverifiedDraftThreads.contains(selectedThreadID)
      {
        self.selectedThreadID = nil
      }
    }
  }

  func notificationReadStateChanged() {
    notificationReadRevision += 1
    didRefreshReadState()
  }

  func reportWorkspaceFailure(_ failure: Error) { handle(failure) }

  private func handle(_ failure: Error) {
    guard !closed else { return }
    if let unavailable = failure as? UnavailableChatThread {
      if list.confirmUnavailable(unavailable.id) { requestRefresh(.threadList) }
    } else if (failure as? APIClientError)?.statusCode == 426 {
      needsUpgrade = true
      close()
    }
  }
}

extension WorkspaceStore {
  /// The workspace's own status: a required update, sidebar restoration, and the new chat's
  /// composer readiness, creation, submission, Project, failure and composer. References compare
  /// by identity.
  struct Shell: Equatable {
    var needsUpgrade = false
    /// Mount the sidebar with its cached chats, Projects and disclosure restored together.
    var hasRestoredSidebar = false
    /// The workspace's own composer is prepared, so a system entry can open a new chat.
    var isComposerReady = false
    var isCreating = false
    var newChatSubmission: NewChatSubmission?
    var newChatProjectID: String?
    var error: String?
    var newComposer: ComposerDraftStore

    static func == (lhs: Self, rhs: Self) -> Bool {
      lhs.needsUpgrade == rhs.needsUpgrade && lhs.hasRestoredSidebar == rhs.hasRestoredSidebar
        && lhs.isComposerReady == rhs.isComposerReady && lhs.isCreating == rhs.isCreating
        && lhs.newChatSubmission === rhs.newChatSubmission
        && lhs.newChatProjectID == rhs.newChatProjectID && lhs.error == rhs.error
        && lhs.newComposer === rhs.newComposer
    }
  }

  /// What chat actions depend on: a required update and a new chat being created, with the
  /// workspace's last failure.
  struct ActionStatus: Equatable {
    var needsUpgrade: Bool
    var isCreating: Bool
    var error: String?

    init(_ shell: Shell) {
      needsUpgrade = shell.needsUpgrade
      isCreating = shell.isCreating
      error = shell.error
    }
  }

  /// The current value of `actionStatusValue`.
  var actionStatus: ActionStatus { ActionStatus(shell) }

  /// The current value of `shellValue`.
  var shell: Shell {
    // A synchronous local business value, not a network or persistence boundary.
    do { return try resources.store.get(shellValue) } catch {
      preconditionFailure("Cannot read the workspace status: \(error)")
    }
  }
  private(set) var needsUpgrade: Bool {
    get { shell.needsUpgrade }
    set { updateShell { $0.needsUpgrade = newValue } }
  }
  private(set) var hasRestoredSidebar: Bool {
    get { shell.hasRestoredSidebar }
    set { updateShell { $0.hasRestoredSidebar = newValue } }
  }
  private var workspaceComposerReady: Bool { shell.isComposerReady }
  private(set) var isCreating: Bool {
    get { shell.isCreating }
    set { updateShell { $0.isCreating = newValue } }
  }
  private(set) var newChatSubmission: NewChatSubmission? {
    get { shell.newChatSubmission }
    set { updateShell { $0.newChatSubmission = newValue } }
  }
  private(set) var newChatProjectID: String? {
    get { shell.newChatProjectID }
    set { updateShell { $0.newChatProjectID = newValue } }
  }
  var error: String? {
    get { shell.error }
    set { updateShell { $0.error = newValue } }
  }
  private(set) var newComposer: ComposerDraftStore {
    get { shell.newComposer }
    set { updateShell { $0.newComposer = newValue } }
  }

  /// Whether a system entry can open a new chat, given the workspace status a view resolved.
  func canOpenNewChatFromSystem(_ shell: Shell) -> Bool {
    isForeground && shell.isComposerReady && !shell.isCreating && !shell.needsUpgrade && !closed
  }

  private func updateShell(_ change: (inout Shell) -> Void) {
    var next = shell
    change(&next)
    guard next != shell else { return }
    do { try resources.store.set(shellState, next) } catch {
      preconditionFailure("Cannot publish the workspace status: \(error)")
    }
  }

  private(set) var selectedConversation: ConversationStore? {
    get {
      do { return try resources.store.get(selectedConversationValue) } catch {
        preconditionFailure("Cannot read the selected chat: \(error)")
      }
    }
    set {
      do { try resources.store.set(selectedConversationState, newValue) } catch {
        preconditionFailure("Cannot select the chat: \(error)")
      }
    }
  }

  /// Whether a chat holds text or files the user has not sent. A chat still in memory answers
  /// from its own composer, so leaving a chat marks it at once; others use the API's list. A
  /// view passes the list it resolved from `listedDraftIDs`.
  func hasDraft(_ threadID: String, listed: Set<String>? = nil) -> Bool {
    if let composer = residentComposer(threadID) { return composer.hasContent }
    return (listed ?? sidebarDrafts.threadIDs).contains(threadID)
  }

  /// The composer of a chat held in memory. Views read its `unsentContent` from the session graph.
  /// A row passes the selected chat's owner it resolved, so a new selection re-renders it before
  /// it consults the resident cache.
  func residentComposer(
    _ threadID: String, selected: ConversationStore? = nil
  ) -> ComposerDraftStore? {
    if let conversation = selected ?? selectedConversation, conversation.thread.id == threadID {
      return conversation.composer
    }
    return conversations[threadID]?.composer
  }

  /// Whether the API's list marks a chat that is not held in memory as having a draft.
  func hasListedDraft(_ threadID: String) -> Bool { sidebarDrafts.threadIDs.contains(threadID) }
}

extension WorkspaceStore {
  /// Whether a request that shares chat content on its own may run. Tests and previews have no
  /// account answer and share freely.
  private var sharesContent: @MainActor () async -> Bool {
    let consent = aiDataSharingConsent
    return { await consent?.isGranted() ?? true }
  }

  /// A complete list can omit a chat after rollback. Only the parent can authorize draft cleanup.
  private func confirmAbsences(_ absent: Set<String>) async -> Set<String> {
    let pending = await sync.pendingThreadAbsences()
    unverifiedDraftThreads.formUnion(absent.union(pending))
    var confirmed = Set<String>()
    var dismissed = Set<String>()
    for id in unverifiedDraftThreads {
      guard !closed, !Task.isCancelled else { break }
      guard selectedThreadID == id || hasDraft(id) || draftStorage?.hasThreadDraft(id) == true
      else {
        dismissed.insert(id)
        continue
      }
      do {
        try await sync.confirmThreadAvailable(threadID: id)
        dismissed.insert(id)
      } catch is UnavailableChatThread {
        confirmed.insert(id)
      } catch {
        handle(error)
        // An omitted chat with a local draft stays pending across relaunches.
      }
    }
    // Keep a confirmed loss selected across refreshes until discardDeletedThread reports it.
    unverifiedDraftThreads.subtract(dismissed)
    await sync.resolveThreadAbsences(
      dismissing: dismissed.intersection(pending), unavailable: confirmed)
    return confirmed
  }

  private func discardDeletedThread(_ id: String) -> Bool {
    guard !closed else { return false }
    unverifiedDraftThreads.remove(id)
    let wasSelected = selectedThreadID == id
    conversations.discardDeletedThread(id)
    if wasSelected { selectedThreadID = nil }
    navigation.threadUnavailable(id, wasSelected: wasSelected)
    sidebarDrafts.noteReleased(id, hasDraft: false)
    guard let draftStorage else { return true }
    do {
      try ComposerDraftStore.removeStoredDraft(id, from: draftStorage)
      return true
    } catch {
      Logger(subsystem: "ai.okou.ios", category: "ChatDraft")
        .error(
          "event=chat.draft.remove.failed error=\(error.localizedDescription, privacy: .private)")
      return false
    }
  }
}

extension WorkspaceStore {
  func refreshDraft(_ id: String, version: DraftVersion?) {
    if id == "new" {
      newComposer.remoteDraftChanged(version)
    } else {
      conversations[id]?.composer.remoteDraftChanged(version)
    }
  }

  /// Sidebar activation observes the cached draft resource without invalidating it.
  func activateDrafts() async {
    guard !closed, !needsUpgrade, !Task.isCancelled, draftRepository != nil else { return }
    await sidebarDrafts.activate()
  }

}

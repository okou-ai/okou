import ChatData
import ChatDomain
import Foundation
import SwiftUI

private struct RealtimeTokenEnvelope: Decodable, Sendable {
  let token: String
}

/// Owns startup, foreground suspension and coalesced realtime invalidation reads.
@MainActor
final class WorkspaceSynchronization {
  private weak var workspace: WorkspaceStore?
  private let client: APIClient
  private let sync: ChatSync
  private let resources: WorkspaceResources
  private let list: ThreadListStore
  private let projects: ChatProjectStore
  private let modelStore: ChatModelStore
  private let conversations: WorkspaceConversations
  private let modelBootstrap: WorkspaceReadBootstrap?
  private let projectBootstrap: WorkspaceReadBootstrap?
  private let indicatorsBootstrap: WorkspaceReadBootstrap?
  private let createRealtime: RealtimeService.ClientFactory?
  private let lifecycleTasks: LifecycleTasks
  private let conversationLimit: Int
  private let didRestoreSidebar: @MainActor () -> Void
  private let notificationRevision: @MainActor () -> Int
  private let notificationChanged: @MainActor () -> Void
  private let didFail: @MainActor (Error) -> Void
  private var closed: Bool { workspace?.isClosed != false }
  private var needsUpgrade: Bool { workspace?.needsUpgrade != false }
  private var selectedThreadID: String? { workspace?.selectedThreadID }
  private var selectedConversation: ConversationStore? { workspace?.selectedConversation }

  init(
    workspace: WorkspaceStore, client: APIClient, sync: ChatSync, resources: WorkspaceResources,
    list: ThreadListStore, projects: ChatProjectStore, modelStore: ChatModelStore,
    conversations: WorkspaceConversations,
    modelBootstrap: WorkspaceReadBootstrap?, projectBootstrap: WorkspaceReadBootstrap?,
    indicatorsBootstrap: WorkspaceReadBootstrap?, createRealtime: RealtimeService.ClientFactory?,
    lifecycleTasks: LifecycleTasks, conversationLimit: Int,
    didRestoreSidebar: @escaping @MainActor () -> Void,
    notificationRevision: @escaping @MainActor () -> Int,
    notificationChanged: @escaping @MainActor () -> Void,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.workspace = workspace
    self.client = client
    self.sync = sync
    self.resources = resources
    self.list = list
    self.projects = projects
    self.modelStore = modelStore
    self.conversations = conversations
    self.modelBootstrap = modelBootstrap
    self.projectBootstrap = projectBootstrap
    self.indicatorsBootstrap = indicatorsBootstrap
    self.createRealtime = createRealtime
    self.lifecycleTasks = lifecycleTasks
    self.conversationLimit = conversationLimit
    self.didRestoreSidebar = didRestoreSidebar
    self.notificationRevision = notificationRevision
    self.notificationChanged = notificationChanged
    self.didFail = didFail
  }

  func cancelRefresh() {
    startupGeneration = UUID()
    cancelWorkers()
  }

  func stopRealtime() {
    realtime?.stop()
    realtime = nil
  }

  var connectionStatus: RealtimeConnectionStatus { resources.connectionStatus }
  private(set) var realtime: RealtimeService?
  // Only reads with a common consistency boundary wait for each other. Each group owns at
  // most one worker and one coalesced follow-up batch, even during a burst of notifications.
  private enum Resource: CaseIterable {
    case chats, models, projects, integrations
  }
  private var pending: [Resource: Set<ChatInvalidation>] = [:]
  private var workers: [Resource: Task<Void, Never>] = [:]
  private var frontierWorker: Task<Void, Never>?
  private var pendingFrontierRefresh = false
  private var pendingArtifactDirectoryRefresh = false
  private(set) var refreshGeneration = UUID()
  private(set) var refreshSuspended = false
  private var historyWarmingPending = false
  private(set) var scenePhase = ScenePhase.inactive
  var isForeground: Bool { scenePhase == .active }
  private var startupGeneration = UUID()

  func start(userID: String, workspaceID: String) async {
    guard let workspace else { return }
    guard !closed, !Task.isCancelled else { return }
    let generation = UUID()
    startupGeneration = generation
    realtime?.stop()
    realtime = nil
    defer {
      list.discardStartupList(for: generation)
      if Task.isCancelled, startupGeneration == generation {
        realtime?.stop()
        realtime = nil
      }
    }
    async let cachedList: Void = list.restoreCached(forStartup: generation)
    async let cachedProjects: Void = projects.restore()
    async let cachedDraft = workspace.readWorkspaceDraft()
    await cachedList
    await cachedProjects
    let localDraft = await cachedDraft
    guard canContinueStartup(generation) else { return }
    workspace.prepareWorkspaceComposer(restoring: localDraft)
    guard canContinueStartup(generation) else { return }
    didRestoreSidebar()
    await withTaskCancellationHandler {
      let realtime = RealtimeService(
        userID: userID, workspaceID: workspaceID,
        tokenProvider: { [weak self] in
          guard let self else { throw CancellationError() }
          return try await self.realtimeToken(generation)
        },
        onChange: { [weak self] change in
          guard let self, !closed, !needsUpgrade else { return }
          requestRefresh(change)
        },
        onConnection: { [weak self] status in
          guard let self, !closed else { return }
          resources.recordConnection(status)
          modelBootstrap?.connectionChanged(status)
          projectBootstrap?.connectionChanged(status)
          indicatorsBootstrap?.connectionChanged(status)
        },
        createRealtime: createRealtime, lifecycleTasks: lifecycleTasks)
      self.realtime = realtime
      realtime.setForeground(isForeground)
      realtime.start()
      await refresh([.startup])
    } onCancel: {
      Task { @MainActor [weak self] in
        guard let self, startupGeneration == generation else { return }
        realtime?.stop()
        realtime = nil
        list.cancelRefresh()
      }
    }
  }

  private func realtimeToken(_ generation: UUID) async throws -> String {
    guard canContinueStartup(generation) else { throw CancellationError() }
    do {
      let response: RealtimeTokenEnvelope = try await client.request("/api/realtime/token")
      guard canContinueStartup(generation) else { throw CancellationError() }
      guard !response.token.isEmpty else { throw APIClientError.incompatibleData }
      return response.token
    } catch let error as APIClientError where error.statusCode == 426 {
      // The SDK owns transport retries but cannot enforce the workspace version boundary.
      if canContinueStartup(generation) { didFail(error) }
      throw error
    }
  }

  private func canContinueStartup(_ generation: UUID) -> Bool {
    !closed && !needsUpgrade && !Task.isCancelled && startupGeneration == generation
  }

  func setPhase(_ phase: ScenePhase) {
    guard let workspace else { return }
    guard !closed else { return }
    let wasForeground = isForeground
    scenePhase = phase
    let active = phase == .active
    // Background suspension survives the intermediate inactive phase on the way back.
    let resuming = refreshSuspended
    guard wasForeground != active || (phase == .background && !refreshSuspended) else { return }
    realtime?.setForeground(active)
    if phase == .background {
      modelBootstrap?.beginRecovery()
      projectBootstrap?.beginRecovery()
      refreshSuspended = true
      refreshGeneration = UUID()
      cancelWorkers()
      historyWarmingPending = false
      conversations.suspendWarming()
      if list.cancelRefresh() { enqueue(.threadList) }
      for conversation in conversations.values { conversation.cancelRefresh() }
      // Other resources revalidate on return; list reads retain only unfinished or new work.
      enqueue(.foregroundResume)
    } else if active {
      refreshSuspended = false
      if historyWarmingPending { startHistoryWarming() }
      if resuming, connectionStatus == .connected {
        _ = modelBootstrap?.subscriptionsReady()
      }
      if resuming, realtime?.hasContinuousSubscription == true {
        projectBootstrap?.resumeContinuously()
      }
    }
    workspace.newComposer.setScenePhase(phase)
    workspace.forYou.direction?.composer.setScenePhase(phase)
    workspace.fork?.composer.setScenePhase(phase)
    for conversation in conversations.values { conversation.composer.setScenePhase(phase) }
    // The scene transition already handled voice for every composer that lost focus.
    selectedConversation?.reconcileVisibility(suspendHiddenVoice: active)
    if active && resuming {
      (selectedConversation?.composer ?? workspace.newComposer).requestSync()
    }
  }

  func requestRefresh(_ invalidation: ChatInvalidation = .reconnected) {
    guard !closed, !needsUpgrade else { return }
    if invalidation == .realtimeResume || invalidation == .realtimeGap {
      modelBootstrap?.beginRecovery()
    }
    if invalidation == .realtimeGap {
      projectBootstrap?.requireRecoveryRead()
      workspace?.newComposer.recoverDraftSubscription()
      for conversation in conversations.values { conversation.composer.recoverDraftSubscription() }
    } else if invalidation == .realtimeResume {
      projectBootstrap?.resumeContinuously()
    }
    enqueue(invalidation)
    startWorkers()
  }

  private func enqueue(_ change: ChatInvalidation) {
    func add(_ resource: Resource) {
      pending[resource, default: []].insert(change)
    }
    switch change {
    case .artifactDirectory:
      workspace?.settingsResources.artifactDirectory.refresh()
    case .startup, .reconnected, .foregroundResume, .realtimeGap:
      pendingFrontierRefresh = true
      pendingArtifactDirectoryRefresh = true
      for resource in Resource.allCases { add(resource) }
    case .realtimeResume:
      add(.models)
      add(.projects)
      add(.integrations)
    case .draft(let id, let version): workspace?.refreshDraft(id, version: version)
    case .threadList:
      add(.chats)
      add(.models)
      add(.projects)
    case .history, .detail:
      add(.chats)
      add(.integrations)
    case .indicators, .readCursor, .usage:
      add(.chats)
    case .modelPreference, .remoteDevices, .runModels:
      add(.models)
    case .computerAccess, .connectorAccounts, .mailDraft, .forYou:
      add(.integrations)
    }
    if selectedConversation?.modelSelection?.needsThreadReadback == true { add(.models) }
  }

  private func cancelWorkers() {
    frontierWorker?.cancel()
    frontierWorker = nil
    for task in workers.values { task.cancel() }
    workers.removeAll()
  }

  private func primeSyncFrontier(generation: UUID) async {
    do {
      _ = try await sync.refreshSyncFrontier()
    } catch is CancellationError {
      return
    } catch {
      if canRefresh(generation) { didFail(error) }
    }
  }

  private func startWorkers() {
    guard !closed, !needsUpgrade, !refreshSuspended else { return }
    let generation = refreshGeneration
    if pendingFrontierRefresh {
      guard frontierWorker == nil else { return }
      pendingFrontierRefresh = false
      let refreshArtifacts = pendingArtifactDirectoryRefresh
      pendingArtifactDirectoryRefresh = false
      let task = Task { [weak self, weak workspace = workspace] in
        guard let self, let workspace else { return }
        defer { withExtendedLifetime(workspace) {} }
        defer {
          if refreshGeneration == generation { frontierWorker = nil }
        }
        await primeSyncFrontier(generation: generation)
        guard canRefresh(generation) else { return }
        if refreshArtifacts {
          workspace.settingsResources.artifactDirectory.refresh()
        }
        startResourceWorkers(generation: generation)
      }
      frontierWorker = task
      lifecycleTasks.track(task)
      return
    }
    guard frontierWorker == nil else { return }
    startResourceWorkers(generation: generation)
  }

  private func startResourceWorkers(generation: UUID) {
    for resource in Resource.allCases where pending[resource] != nil && workers[resource] == nil {
      let worker = Task { [weak self, weak workspace = workspace] in
        guard let self, let workspace else { return }
        defer { withExtendedLifetime(workspace) {} }
        defer {
          if refreshGeneration == generation { workers[resource] = nil }
        }
        while canRefresh(generation), let batch = pending.removeValue(forKey: resource) {
          switch resource {
          case .chats:
            await refreshChats(batch)
          case .models:
            // Publishing the list can supply a missing row or reveal a conflict with a
            // confirmed model. Start independent model reads before waiting for that row.
            let waitingForRow =
              selectedThreadID != nil
              && (selectedConversation == nil || batch.contains(where: \.refreshesThreadList))
            let row = waitingForRow ? workers[.chats] : nil
            await refreshModels(batch)
            await row?.value
            if canRefresh(generation) { await refreshSelection(batch) }
          case .projects:
            await refreshProjects(batch)
          case .integrations:
            await refreshIntegrations(batch)
          }
        }
      }
      workers[resource] = worker
      lifecycleTasks.track(worker)
    }
  }

  private func canRefresh(_ generation: UUID) -> Bool {
    !closed && !needsUpgrade && !refreshSuspended && !Task.isCancelled
      && generation == refreshGeneration
  }

  func resumePendingRefresh() -> Task<Void, Never>? {
    guard !closed, !needsUpgrade, !refreshSuspended else { return nil }
    startWorkers()
    let frontier = frontierWorker
    let active = Array(workers.values)
    guard frontier != nil || !active.isEmpty else { return nil }
    return Task {
      await frontier?.value
      for worker in self.workers.values { await worker.value }
      for worker in active { await worker.value }
    }
  }

  /// Awaitable refresh boundary used by manual refresh and deterministic HTTP tests.
  func refresh(_ batch: Set<ChatInvalidation> = [.reconnected]) async {
    guard !closed, !needsUpgrade, !Task.isCancelled else { return }
    if refreshSuspended {
      for change in batch where change.refreshesThreadList { enqueue(change) }
      return
    }
    let generation = refreshGeneration
    if batch.contains(where: \.requiresFullRefresh) {
      await primeSyncFrontier(generation: generation)
      guard canRefresh(generation) else { return }
      workspace?.settingsResources.artifactDirectory.refresh()
    }
    async let models: Void = refreshModels(batch)
    async let projectList: Void = refreshProjects(batch)
    async let integrations: Void = refreshIntegrations(batch)
    await refreshChats(batch)
    await models
    await projectList
    await integrations
    if canRefresh(generation) { await refreshSelection(batch) }
  }

  private func refreshSelection(_ batch: Set<ChatInvalidation>) async {
    if modelStore.configuration != nil,
      batch.contains(where: \.requiresFullRefresh)
        || selectedConversation?.modelSelection?.needsThreadReadback == true
    {
      await selectedConversation?.modelSelection?.refresh()
    }
  }

  private func refreshIntegrations(_ batch: Set<ChatInvalidation>) async {
    async let accessRefresh: Void = refreshComputerAuthorizations(batch)
    async let mailRefresh: Void = refreshMailDrafts(batch)
    if batch.contains(.forYou)
      || !batch.isDisjoint(with: [.foregroundResume, .realtimeGap, .reconnected])
    {
      do { try resources.refreshForYouSummary() } catch { didFail(error) }
    }
    if batch.contains(where: \.requiresFullRefresh) || batch.contains(.connectorAccounts)
      || batch.contains(.realtimeResume)
    {
      do {
        // Refresh visible readers only after the new checkpoint is available.
        if try await resources.connectorAccess.refreshDirectory(), !closed, !Task.isCancelled {
          async let settings: Void? = modelStore.settingsConnectors?.refreshMemberDirectory()
          await selectedConversation?.modelSelection?.connectors.refreshMemberDirectory()
          await settings
        }
      } catch {
        if !Task.isCancelled { didFail(error) }
      }
    }
    await accessRefresh
    await mailRefresh
  }

  private func refreshChats(_ batch: Set<ChatInvalidation>) async {
    let generation = refreshGeneration
    let full = batch.contains(where: \.requiresFullRefresh)
    let observedNotificationRevision = notificationRevision()
    let selectedBeforeRefresh = selectedThreadID
    let awaitingSelectedThread = selectedThreadID != nil && selectedConversation == nil
    async let historyRefresh: Void = refreshConversations(batch, generation: generation)
    async let indicatorsRefresh: Void = refreshIndicators(batch)
    guard refreshGeneration == generation, !Task.isCancelled else { return }
    if batch.contains(where: \.refreshesThreadList) {
      await list.refresh(includingIndicators: false)
    }
    guard canRefresh(generation) else { return }
    await historyRefresh
    if awaitingSelectedThread, selectedThreadID == selectedBeforeRefresh {
      await selectedConversation?.refresh(waitForCurrent: true)
    }
    await indicatorsRefresh
    guard canRefresh(generation) else { return }
    if full || batch.contains(.readCursor), selectedThreadID == selectedBeforeRefresh {
      // Either independent read can finish first. Confirm read state with both
      // published results, before waiting on unrelated workspace resources.
      await selectedConversation?.reconcileReadState()
    }
    guard canRefresh(generation) else { return }
    await conversations.trimConversations(limit: conversationLimit)
    guard canRefresh(generation) else { return }
    if notificationRevision() == observedNotificationRevision,
      batch.contains(.indicators) || batch.contains(.readCursor)
        || batch.contains(.realtimeGap) || batch.contains(.reconnected)
    {
      // These signals can affect receipts outside the sidebar or leave unreadAt unchanged.
      notificationChanged()
    }
    if batch.contains(.startup) || batch.contains(.foregroundResume) {
      startHistoryWarming()
    }
  }

  private func startHistoryWarming() {
    // Startup can finish while the scene is still inactive.
    historyWarmingPending = !isForeground
    if isForeground { conversations.requestHistoryWarming() }
  }

  private func refreshComputerAuthorizations(_ batch: Set<ChatInvalidation>) async {
    guard let conversation = selectedConversation else { return }
    if batch.contains(.computerAccess) || batch.contains(.connectorAccounts)
      || batch.contains(where: \.requiresFullRefresh)
      || batch.contains(.detail(threadID: conversation.thread.id))
      || batch.contains(.history(threadID: conversation.thread.id))
    {
      await conversation.approvals.refreshComputers()
    }
  }

  private func refreshMailDrafts(_ batch: Set<ChatInvalidation>) async {
    guard let conversation = selectedConversation else { return }
    if batch.contains(where: \.requiresFullRefresh) || batch.contains(.realtimeResume)
      || batch.contains(.connectorAccounts)
    {
      await conversation.approvals.refreshMailDrafts()
    } else {
      let ids = Set(
        batch.compactMap { invalidation -> String? in
          if case .mailDraft(let id) = invalidation { return id }
          return nil
        })
      if !ids.isEmpty { await conversation.approvals.refreshMailDrafts(ids: ids) }
    }
  }

  private func refreshModels(_ batch: Set<ChatInvalidation>) async {
    if batch.contains(.remoteDevices) || batch.contains(.foregroundResume)
      || batch.contains(.realtimeGap)
    {
      resources.remoteDevices.refresh()
    }
    let full = batch.contains(where: \.requiresFullRefresh)
    if modelStore.active
      && (full || batch.contains(.runModels) || batch.contains(.modelPreference)
        || batch.contains(.realtimeResume))
    {
      await modelStore.refresh(batch)
    } else if full || batch.contains(.realtimeResume) {
      do { try resources.invalidate(batch) } catch { didFail(error) }
    }
  }

  private func refreshIndicators(_ batch: Set<ChatInvalidation>) async {
    let immediate =
      batch.contains(.indicators) || batch.contains(.readCursor)
      || batch.contains {
        $0.requiresFullRefresh && $0 != .startup
      }
    if immediate || batch.contains(.startup) {
      await list.refreshIndicators(waitForSubscriptions: !immediate)
    }
  }
}

extension WorkspaceSynchronization {
  private func refreshProjects(_ batch: Set<ChatInvalidation>) async {
    let generation = refreshGeneration
    let recovery =
      batch.contains(.foregroundResume) || batch.contains(.realtimeResume)
      || batch.contains(.realtimeGap)
    var reload = batch.contains(.threadList) || batch.contains(.reconnected)
    if batch.contains(.startup) {
      reload = (projectBootstrap?.beginStartup() ?? true) || reload
    }
    guard projects.active else { return }
    if recovery {
      if let projectBootstrap {
        do { try await projectBootstrap.wait() } catch is CancellationError {
          return
        } catch {
          didFail(error)
          return
        }
        guard !closed, !Task.isCancelled, refreshGeneration == generation else { return }
        reload = projectBootstrap.needsRecoveryRead || reload
      } else {
        reload = batch.contains(.foregroundResume) || batch.contains(.realtimeGap) || reload
      }
    }
    if reload {
      await projects.refresh()
    } else if recovery || batch.contains(.startup) {
      await projects.activate()
    }
  }

  private func refreshConversations(_ batch: Set<ChatInvalidation>, generation: UUID) async {
    var ids = Set<String>()
    for invalidation in batch {
      switch invalidation {
      case .history(let id), .detail(let id): ids.insert(id)
      default: break
      }
    }
    if batch.contains(where: \.requiresFullRefresh) || batch.contains(.readCursor),
      let selectedThreadID
    {
      ids.insert(selectedThreadID)
    }
    let ordered = ids.sorted { lhs, rhs in
      if lhs == rhs { return false }
      if lhs == selectedThreadID { return true }
      if rhs == selectedThreadID { return false }
      return lhs < rhs
    }
    for id in ordered {
      guard !Task.isCancelled, refreshGeneration == generation else { return }
      // Dormant conversations read their durable state when opened.
      if let conversation = conversations[id] {
        await conversation.refresh(waitForCurrent: true)
      } else if selectedThreadID == id {
        await workspace?.conversation(for: id)?.refresh(waitForCurrent: true)
      }
    }
    var usageIDs = Set<String>()
    for invalidation in batch {
      if case .usage(let id) = invalidation { usageIDs.insert(id) }
    }
    if batch.contains(where: \.requiresFullRefresh), let selectedThreadID {
      usageIDs.insert(selectedThreadID)
    }
    for id in usageIDs {
      conversations[id]?.runUsage.invalidate()
    }
  }
}

import CCState
import ChatData
import ChatDomain
import Foundation

/// Workspace navigation and action feedback survive temporary presentation changes.
@MainActor
final class WorkspaceChatActions {
  private weak var workspace: WorkspaceStore?
  private let client: APIClient
  private let sync: ChatSync
  private let commands: ChatCommands
  private let lifecycleTasks: LifecycleTasks
  private let handle: @MainActor (Error) -> Void
  private let didSelect: @MainActor (ChatThread) -> Void
  private let didFinishOpening: @MainActor () -> Void
  private let isResident: @MainActor (String) -> Bool
  private var closed = false
  private var needsUpgrade: Bool { workspace?.needsUpgrade ?? true }
  private var chatLinkRequestID = UUID()
  // Request coordination is native. Views only read the workspace's presentation graph.
  private(set) var openingThreadID: String?

  private struct Presentation {
    var chatLinkError: String?
    var feedback: ChatThreadFeedback?
    /// Failed writes remain recoverable on return, even if a newer chat owned the banner.
    var archiveFailures: [ChatThreadFeedback] = []
    var fork: ChatForkStore?
    var threadPreview: ChatThreadPreviewResources?
  }

  private let graph: CCState.Store
  private let state = CCState.State(Presentation())
  let noticesValue: Computed<ChatActionNotices>
  let linkErrorValue: Computed<String?>
  let forkValue: Computed<ChatForkStore?>
  let previewValue: Computed<ChatThreadPreviewResources?>

  private var presentation: Presentation {
    get {
      do { return try graph.get(state) } catch {
        preconditionFailure("Cannot read chat actions: \(error)")
      }
    }
    set {
      do { try graph.set(state, newValue) } catch {
        preconditionFailure("Cannot update chat actions: \(error)")
      }
    }
  }

  private func update(_ change: (inout Presentation) -> Void) {
    var next = presentation
    change(&next)
    presentation = next
  }

  var notices: ChatActionNotices {
    do { return try graph.get(noticesValue) } catch {
      preconditionFailure("Cannot read chat notices: \(error)")
    }
  }

  var threadFeedback: ChatThreadFeedback? {
    guard let workspace else { return nil }
    return notices.visible(in: workspace.sidebarInteraction)
  }

  var chatLinkError: String? { presentation.chatLinkError }
  var fork: ChatForkStore? { presentation.fork }
  var threadPreview: ChatThreadPreviewResources? { presentation.threadPreview }

  init(
    workspace: WorkspaceStore, client: APIClient, sync: ChatSync, commands: ChatCommands,
    lifecycleTasks: LifecycleTasks,
    didSelect: @escaping @MainActor (ChatThread) -> Void,
    didFinishOpening: @escaping @MainActor () -> Void,
    isResident: @escaping @MainActor (String) -> Bool,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    graph = workspace.graph
    let state = state
    let selection = workspace.selectedThreadValue
    let filter = workspace.sidebar.filterValue
    noticesValue = Computed { get in
      let current = try get(state)
      // Page identity matters only for Undo and retry, not for ordinary feedback.
      let dependsOnVisit =
        current.feedback?.archiveVisit != nil || !current.archiveFailures.isEmpty
      return try ChatActionNotices(
        feedback: current.feedback, archiveFailures: current.archiveFailures,
        filter: dependsOnVisit ? get(filter) : .recent,
        selection: dependsOnVisit ? get(selection) : nil)
    }
    linkErrorValue = Computed { get in try get(state).chatLinkError }
    forkValue = Computed(equals: { $0 === $1 }, { get in try get(state).fork })
    previewValue = Computed(equals: { $0 === $1 }, { get in try get(state).threadPreview })
    self.workspace = workspace
    self.client = client
    self.sync = sync
    self.commands = commands
    self.lifecycleTasks = lifecycleTasks
    self.didSelect = didSelect
    self.didFinishOpening = didFinishOpening
    self.isResident = isResident
    handle = didFail
  }

  func cancelOpening() {
    chatLinkRequestID = UUID()
    openingThreadID = nil
  }

  func previewChat(_ id: String) {
    guard let workspace else { return }
    guard !closed, !needsUpgrade, threadPreview?.threadID != id,
      workspace.list.threads.contains(where: { $0.id == id })
    else { return }
    threadPreview?.close()
    // Share serialized history reads without retaining a conversation, draft or realtime work.
    presentation.threadPreview = ChatThreadPreviewResources(
      threadID: id, graph: workspace.graph, sync: sync,
      didFinish: { [weak self, sync] in
        guard self?.isResident(id) != true else { return }
        _ = await sync.releaseHistory(threadID: id)
      },
      didFail: { [weak self] in self?.handle($0) })
  }

  func dismissChatPreview(_ id: String) {
    guard threadPreview?.threadID == id else { return }
    threadPreview?.close()
    presentation.threadPreview = nil
  }

  func selectChat(_ id: String) {
    guard let workspace else { return }
    guard !closed, let thread = workspace.list.threads.first(where: { $0.id == id }) else { return }
    chatLinkRequestID = UUID()
    openingThreadID = nil
    didSelect(thread)
  }

  func dismissChatLinkError() { presentation.chatLinkError = nil }

  func openChatLink(_ destination: ChatLinkDestination) async -> Bool {
    guard let workspace else { return false }
    guard !closed, !needsUpgrade, !Task.isCancelled else { return false }
    // A user opening a link owns navigation while its destination is being resolved.
    workspace.sidebarInteraction.beginVisit()
    let requestID = UUID()
    chatLinkRequestID = requestID
    openingThreadID = nil
    presentation.chatLinkError = nil
    defer {
      if chatLinkRequestID == requestID {
        openingThreadID = nil
        didFinishOpening()
      }
    }
    func ownsRequest() -> Bool {
      !closed && !needsUpgrade && !Task.isCancelled && chatLinkRequestID == requestID
    }
    do {
      let id: String
      let runID: String?
      switch destination {
      case .thread(let threadID, let sourceRunID):
        id = threadID
        runID = sourceRunID
      case .workflow(let workflowID):
        let threadID = try await client.workflowChatThreadID(workflowID)
        guard ownsRequest() else { return false }
        guard let threadID else {
          presentation.chatLinkError = "This workflow's chat is no longer available."
          return false
        }
        id = threadID
        runID = nil
      }
      await workspace.list.restoreCached()
      guard ownsRequest() else { return false }
      if !workspace.list.threads.contains(where: { $0.id == id }) {
        let refreshed = await workspace.list.refresh(waitForCurrent: true)
        guard ownsRequest(), refreshed, workspace.list.error == nil else { return false }
      }
      guard ownsRequest() else { return false }
      // Keep the destination resident while its history resolves the run anchor.
      openingThreadID = id
      guard let conversation = workspace.conversation(for: id) else {
        presentation.chatLinkError = "This chat is no longer available in this workspace."
        return false
      }
      didSelect(conversation.thread)
      await conversation.restoreCached()
      guard ownsRequest() else { return false }
      if let runID {
        if !conversation.revealRun(runID) {
          await conversation.refresh(waitForCurrent: true)
          guard ownsRequest() else { return false }
          _ = conversation.revealRun(runID)
        }
      }
      guard ownsRequest() else { return false }
      return true
    } catch is CancellationError {
      return false
    } catch {
      guard ownsRequest() else { return false }
      presentation.chatLinkError = error.localizedDescription
      handle(error)
      return false
    }
  }

  func openSearchResult(_ id: String) async -> Bool {
    guard let workspace else { return false }
    guard !closed, !needsUpgrade else { return false }
    let searchID = workspace.search.requestID
    guard workspace.search.ownsPresentation(searchID) else { return false }
    workspace.search.setOpeningError(nil)
    let needsRefresh = !workspace.list.threads.contains(where: { $0.id == id })
    if needsRefresh {
      guard await workspace.list.refresh(waitForCurrent: true) else { return false }
    }
    guard !closed, !Task.isCancelled else { return false }
    guard workspace.search.ownsPresentation(searchID) else { return false }
    guard !needsRefresh || workspace.list.error == nil else { return false }
    guard workspace.list.threads.contains(where: { $0.id == id }) else {
      workspace.search.setOpeningError("This chat is no longer available. Refresh and try again.")
      return false
    }
    // Like the PWA, message hits open the chat at its existing reading position.
    selectChat(id)
    workspace.search.dismiss()
    return true
  }

  func dismissThreadFeedback(_ id: UUID) {
    update { next in
      if next.feedback?.id == id { next.feedback = nil }
      next.archiveFailures.removeAll { $0.id == id }
    }
  }

  func performThreadFeedback(_ id: UUID) async {
    guard let current = threadFeedback, current.id == id, current.actionTitle != nil else { return }
    dismissThreadFeedback(id)
    await current.action()
  }

  @discardableResult
  func moveToProject(
    _ id: String, projectID: String?, didBegin: @MainActor () -> Void = {}
  ) async -> Bool {
    guard let workspace else { return false }
    guard !closed, !needsUpgrade else { return false }
    return await workspace.list.setProject(
      id, projectID: projectID,
      onFailure: { [weak self] message in
        guard let self, !closed, !needsUpgrade else { return }
        presentation.feedback = ChatThreadFeedback(
          threadID: id, message: message, actionTitle: "Retry", persists: true, kind: .error
        ) { [weak self] in
          await self?.moveToProject(id, projectID: projectID)
        }
      },
      didBegin: {
        if presentation.feedback?.threadID == id { presentation.feedback = nil }
        if let projectID { workspace.projects.expand(projectID) }
        didBegin()
      })
  }

  private struct ArchiveChange {
    let threadID: String
    let archived: Bool
    let isUndo: Bool
    var returnsToChat: Bool
    let eventID = UUID().uuidString.lowercased()
  }

  @discardableResult
  func setArchived(_ id: String, archived: Bool, leaveDetail: Bool = false) async -> Bool {
    let leaving = archived && leaveDetail && workspace?.selectedThreadID == id
    let change = ArchiveChange(
      threadID: id, archived: archived, isUndo: false, returnsToChat: leaving)
    return await applyArchiveChange(change, leaveDetail: leaving)
  }

  @discardableResult
  private func applyArchiveChange(
    _ change: ArchiveChange, leaveDetail: Bool = false, retry: Bool = false
  ) async -> Bool {
    let id = change.threadID
    guard let workspace, !closed, !needsUpgrade, workspace.list.canUpdate(id),
      let thread = workspace.list.threads.first(where: { $0.id == id })
    else { return false }
    guard !workspace.isCreating || (!leaveDetail && !(change.isUndo && change.returnsToChat))
    else { return false }
    var failure: String?
    var pending: ChatThreadFeedback?
    let succeeded = await workspace.list.setArchived(
      thread, archived: change.archived, eventID: change.eventID, retry: retry,
      onFailure: { failure = $0 },
      didBegin: {
        // The automatic return to the list is part of this action's visit.
        if leaveDetail { workspace.sidebarInteraction.setOpen(true) }
        pending = ChatThreadFeedback(
          threadID: id,
          message: change.archived
            ? String(localized: "Archiving chat…") : String(localized: "Unarchiving chat…"),
          actionTitle: nil, persists: true, isWorking: true,
          archiveVisit: ArchiveFeedbackVisit(workspace)
        ) {}
        self.update { next in
          next.archiveFailures.removeAll { $0.threadID == id }
          next.feedback = pending
        }
      })
    guard !closed, !needsUpgrade else { return false }
    if succeeded { workspace.notificationReadStateChanged() }
    guard let pending, let source = pending.archiveVisit else { return succeeded }
    if let failure {
      guard workspace.list.threads.contains(where: { $0.id == id }),
        presentation.feedback?.threadID != id || presentation.feedback?.id == pending.id
      else { return false }
      let recovery = archiveFailure(
        change, source: source, title: thread.titleParts.text, reason: failure)
      update { next in
        next.archiveFailures.append(recovery)
        if next.feedback?.id == pending.id { next.feedback = recovery }
      }
    } else if presentation.feedback?.id == pending.id {
      if succeeded, source == ArchiveFeedbackVisit(workspace),
        workspace.list.threads.first(where: { $0.id == id })?.isArchived == change.archived
      {
        confirmArchiveChange(change, in: workspace)
      } else {
        presentation.feedback = nil
      }
    }
    return succeeded
  }

  private func archiveFailure(
    _ change: ArchiveChange, source: ArchiveFeedbackVisit, title: String, reason: String
  ) -> ChatThreadFeedback {
    ChatThreadFeedback(
      threadID: change.threadID,
      message: change.archived
        ? String(localized: "Couldn’t confirm archiving “\(title)”.")
        : String(localized: "Couldn’t confirm unarchiving “\(title)”."),
      actionTitle: String(localized: "Retry"), actionHint: reason, persists: true,
      requiresNavigation: change.isUndo && change.returnsToChat, kind: .error, archiveVisit: source
    ) { [weak self] in
      guard let self, let workspace = self.workspace else { return }
      let current = ArchiveFeedbackVisit(workspace)
      guard current.page == source.page else { return }
      var retried = change
      if current != source { retried.returnsToChat = false }
      await self.applyArchiveChange(retried, retry: true)
    }
  }

  private func confirmArchiveChange(_ change: ArchiveChange, in workspace: WorkspaceStore) {
    let id = change.threadID
    if change.isUndo {
      if change.returnsToChat {
        selectChat(id)
        workspace.sidebarInteraction.setOpen(false)
      }
      presentation.feedback = ChatThreadFeedback(
        threadID: id, message: String(localized: "Undone"), actionTitle: nil,
        kind: .confirmation, archiveVisit: ArchiveFeedbackVisit(workspace)
      ) {}
      return
    }

    let source = ArchiveFeedbackVisit(workspace)
    let message =
      change.archived ? String(localized: "Chat archived") : String(localized: "Chat unarchived")
    presentation.feedback = ChatThreadFeedback(
      threadID: id, message: message, actionTitle: String(localized: "Undo"),
      actionHint: change.returnsToChat
        ? String(localized: "Restores the chat and returns to it.") : "",
      requiresNavigation: change.returnsToChat, archiveVisit: source
    ) { [weak self] in
      guard let self, let workspace = self.workspace, source == ArchiveFeedbackVisit(workspace)
      else { return }
      let undo = ArchiveChange(
        threadID: id, archived: !change.archived, isUndo: true,
        returnsToChat: change.returnsToChat)
      await self.applyArchiveChange(undo)
    }
  }

  /// Deletes a chat the user has confirmed. It leaves the list at once and stays out of it
  /// when the delete is not confirmed; Retry resends the same event.
  @discardableResult
  func deleteThread(_ id: String) async -> Bool {
    guard let workspace else { return false }
    guard !closed, !needsUpgrade, workspace.list.canUpdate(id),
      workspace.list.threads.contains(where: { $0.id == id })
    else { return false }
    return await deleteThread(
      id, eventID: UUID().uuidString.lowercased())
  }

  private func deleteThread(_ id: String, eventID: String) async -> Bool {
    guard let workspace else { return false }
    guard !closed, !needsUpgrade else { return false }
    // Earlier feedback for this chat (Undo archive) has nothing left to act on.
    update { next in
      next.archiveFailures.removeAll { $0.threadID == id }
      if next.feedback?.threadID == id { next.feedback = nil }
    }
    var failure: String?
    let deleted = await workspace.list.delete(
      id, eventID: eventID, onFailure: { failure = $0 })
    guard !closed, !needsUpgrade else { return false }
    if deleted {
      workspace.notificationReadStateChanged()
    } else {
      presentation.feedback = ChatThreadFeedback(
        threadID: id,
        message: failure ?? String(localized: "The chat deletion was not confirmed."),
        actionTitle: String(localized: "Retry"), persists: true, actsOnHiddenChat: true,
        kind: .error
      ) { [weak self] in
        _ = await self?.deleteThread(id, eventID: eventID)
      }
    }
    return deleted
  }

  func setMuted(_ id: String, muted: Bool, markRead: Bool = true) async {
    guard let workspace else { return }
    guard !closed, !needsUpgrade, workspace.list.canMute(id) else { return }
    var failure: String?
    let succeeded = await workspace.list.setMuted(
      id, muted: muted, markRead: markRead, onFailure: { failure = $0 })
    guard !closed, !needsUpgrade else { return }
    if succeeded {
      let message =
        muted
        ? "Chat muted"
        : "Chat unmuted"
      presentation.feedback = ChatThreadFeedback(
        threadID: id, message: message, actionTitle: "Undo"
      ) { [weak self] in
        // Undo restores mute state without clearing unread replies, like the PWA.
        await self?.setMuted(id, muted: !muted, markRead: false)
      }
    } else {
      presentation.feedback = ChatThreadFeedback(
        threadID: id, message: failure ?? "The mute change was not confirmed.",
        actionTitle: "Retry", persists: true, kind: .error
      ) { [weak self] in
        await self?.setMuted(id, muted: muted, markRead: markRead)
      }
    }
  }

  func startFork(_ selection: ChatFeedbackSelection, from conversation: ConversationStore) {
    guard let workspace else { return }
    guard !closed, !needsUpgrade, fork == nil,
      workspace.selectedConversation === conversation,
      let message = conversation.messages.first(where: { $0.id == selection.eventID }),
      message.role == .assistant, !message.isError, !message.isQueued,
      message.text.utf16.elementsEqual(selection.text.utf16), let runID = message.runID
    else { return }
    let newFork = ChatForkStore(
      selection: selection, sourceRunID: runID, projectID: conversation.thread.projectId,
      commands: commands, graph: workspace.graph, models: workspace.modelStore,
      workflowSource: workspace.composerWorkflows,
      lifecycleTasks: lifecycleTasks,
      voiceCapture: workspace.makeVoiceCapture(for: .unassigned),
      didCreate: { [weak self] thread in self?.workspace?.list.insertCreated(thread) },
      didSend: { [weak self] thread in self?.finishFork(thread) },
      didFail: { [weak self] in self?.handle($0) })
    newFork.composer.setScenePhase(workspace.currentScenePhase)
    presentation.fork = newFork
  }

  /// Removes the fork's sheet. A swipe makes SwiftUI clear the sheet's item, and run its
  /// `onDismiss`, from inside its own interactive dismissal. Closing the fork ends native
  /// editing, and a keyboard change there re-enters the sheet's layout and aborts on an
  /// exclusivity violation, so the fork closes on the next main-actor turn.
  func dismissFork() { dismissFork(feedback: nil) }

  private func dismissFork(feedback: ChatThreadFeedback?) {
    guard let fork, !fork.isSending else { return }
    update { next in
      next.fork = nil
      if let feedback { next.feedback = feedback }
    }
    lifecycleTasks.track(Task { @MainActor in fork.close() })
  }

  private func finishFork(_ thread: ChatThread) {
    guard let workspace else { return }
    guard !closed else { return }
    let feedback = ChatThreadFeedback(
      threadID: thread.id, message: String(localized: "New chat created"),
      actionTitle: String(localized: "Open"), requiresNavigation: true,
      action: { [weak self] in self?.selectChat(thread.id) })
    dismissFork(feedback: feedback)
    workspace.requestRefresh(.threadList)
  }

  func threadUnavailable(_ id: String, wasSelected: Bool) {
    if openingThreadID == id { cancelOpening() }
    if threadPreview?.threadID == id { threadPreview?.close() }
    update { next in
      next.archiveFailures.removeAll { $0.threadID == id }
      if next.feedback?.threadID == id, next.feedback?.archiveVisit != nil { next.feedback = nil }
      if next.threadPreview?.threadID == id { next.threadPreview = nil }
      if wasSelected {
        next.feedback = ChatThreadFeedback(
          threadID: id, message: String(localized: "This chat is no longer available."),
          actionTitle: nil, kind: .error, action: {})
      }
    }
  }

  func close() {
    closed = true
    cancelOpening()
    fork?.close()
    threadPreview?.close()
    presentation = Presentation()
  }
}

extension WorkspaceStore {
  var chatLinkError: String? { navigationActions.chatLinkError }

  var threadFeedback: ChatThreadFeedback? { navigationActions.threadFeedback }

  var fork: ChatForkStore? { navigationActions.fork }

  var threadPreview: ChatThreadPreviewResources? { navigationActions.threadPreview }

  func previewChat(_ id: String) {
    navigationActions.previewChat(id)
  }

  func dismissChatPreview(_ id: String) {
    navigationActions.dismissChatPreview(id)
  }

  func selectChat(_ id: String) {
    navigationActions.selectChat(id)
  }

  func dismissChatLinkError() {
    navigationActions.dismissChatLinkError()
  }

  func openChatLink(_ destination: ChatLinkDestination) async -> Bool {
    return await navigationActions.openChatLink(destination)
  }

  func openSearchResult(_ id: String) async -> Bool {
    return await navigationActions.openSearchResult(id)
  }

  func dismissThreadFeedback(_ id: UUID) {
    navigationActions.dismissThreadFeedback(id)
  }

  @discardableResult
  func moveToProject(
    _ id: String, projectID: String?, didBegin: @MainActor () -> Void = {}
  ) async -> Bool {
    return await navigationActions.moveToProject(id, projectID: projectID, didBegin: didBegin)
  }

  @discardableResult
  func setArchived(_ id: String, archived: Bool, leaveDetail: Bool = false) async -> Bool {
    return await navigationActions.setArchived(id, archived: archived, leaveDetail: leaveDetail)
  }

  @discardableResult
  func deleteThread(_ id: String) async -> Bool {
    return await navigationActions.deleteThread(id)
  }

  func setMuted(_ id: String, muted: Bool, markRead: Bool = true) async {
    await navigationActions.setMuted(id, muted: muted, markRead: markRead)
  }

  func startFork(_ selection: ChatFeedbackSelection, from conversation: ConversationStore) {
    navigationActions.startFork(selection, from: conversation)
  }

  func dismissFork() { dismissFork(feedback: nil) }

  private func dismissFork(feedback: ChatThreadFeedback?) {
    navigationActions.dismissFork()
  }

}

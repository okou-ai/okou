import ChatData
import ChatDomain
import Foundation

extension WorkspaceStore {
  struct FirstInputRecord: Codable {
    let attempt: FirstInputAttempt?
  }

  struct FirstInputAttempt: Codable, Equatable {
    let request: ChatFirstInput
    let message: ConversationStore.PendingMessage
    var confirmationOnly = false
    var canRetry: Bool { !confirmationOnly && request.canReplay() }
  }

  func submitFirstInput(
    _ message: ConversationStore.PendingMessage, from composer: ComposerDraftStore,
    options: ChatComposerOptions
  ) async {
    let model = modelStore.configuration.map { _ in newModelSelection.captureNewChatSelection() }
    let effort = newModelSelection.requestedEffort
    var initial = message
    initial.computerAccess = options.computerAccess
    await performFirstInput(from: composer) {
      let request = try await self.commands.prepareFirstInput(
        text: initial.text, attachments: initial.attachments, document: initial.document,
        clientEventID: initial.id, computerAccess: initial.computerAccess,
        modelSelection: model, reasoningEffort: effort)
      try Task.checkCancellation()
      guard !self.isClosed else { return nil }
      let attempt = FirstInputAttempt(request: request, message: initial)
      // Commit identities and the exact request before crossing the network boundary.
      try self.saveFirstInput(attempt)
      return try await self.postFirstInput(attempt)
    }
  }

  /// Startup may observe a lost response. Only an explicit retry can publish the input again.
  func checkFirstInput(retry: Bool) async {
    guard let attempt = shell.firstInput else { return }
    await performFirstInput(from: newComposer) {
      if let thread = try await self.commands.observeFirstInput(attempt.request) {
        return thread
      }
      try Task.checkCancellation()
      guard !self.isClosed, retry, attempt.canRetry else { return nil }
      return try await self.postFirstInput(attempt)
    }
  }

  func keepFirstInputDraft() {
    guard !isClosed, !isCreating, shell.firstInput != nil else { return }
    do {
      try saveFirstInput(nil)
      error = nil
    } catch {
      self.error = error.localizedDescription
    }
  }

  private func postFirstInput(_ attempt: FirstInputAttempt) async throws -> ChatThread {
    do {
      return try await commands.sendFirstInput(attempt.request)
    } catch {
      guard !isClosed, !Task.isCancelled else { throw error }
      if let status = (error as? APIClientError)?.statusCode {
        if status == 409 {
          // The server refused this identity. A later status miss cannot make it replayable.
          var conflict = attempt
          conflict.confirmationOnly = true
          try saveFirstInput(conflict)
        } else if (400..<500).contains(status), status != 408 {
          try saveFirstInput(nil)
        }
      }
      throw error
    }
  }

  private func performFirstInput(
    from composer: ComposerDraftStore,
    operation: @escaping @MainActor () async throws -> ChatThread?
  ) async {
    guard !isCreating, !needsUpgrade, !isClosed, !Task.isCancelled else { return }
    isCreating = true
    newModelSelection.isSending = true
    composer.beginDraftSubmission()
    let task = Task { [weak self] in
      guard let self else { return }
      defer {
        isCreating = false
        newModelSelection.isSending = false
      }
      do {
        try Task.checkCancellation()
        let thread = try await operation()
        try Task.checkCancellation()
        guard !isClosed else { return }
        if let thread, let attempt = shell.firstInput {
          await acceptFirstInput(attempt.message, thread: thread, from: composer)
          return
        }
        error = String(localized: "Delivery not confirmed")
      } catch {
        guard !isClosed, !Task.isCancelled else { return }
        self.error =
          shell.firstInput == nil
          ? ChatRequestFailure.message(for: error) : String(localized: "Delivery not confirmed")
        reportWorkspaceFailure(error)
      }
      await composer.finishDraftSubmission(accepted: false)
    }
    sessionLifecycleTasks.track(task)
    await task.value
  }

  private func acceptFirstInput(
    _ message: ConversationStore.PendingMessage, thread: ChatThread,
    from composer: ComposerDraftStore
  ) async {
    list.insertCreated(thread)
    if selectedThreadID == nil { selectedThreadID = thread.id }
    let conversation = conversation(for: thread.id)
    conversation?.acceptFirstInput(message)
    if selectedThreadID == thread.id, newChatSubmission?.message.id == message.id {
      newChatSubmission?.isReadyForConversation = true
    }
    newModelSelection.connectors.consumeNewChatOptions()
    // A hydrated workspace or a newer edit can coexist with the original submission.
    let matches = composer.value.draftUserMessage?.trimmingWhitespace() == message.document
    if matches { composer.clear() }
    await composer.finishDraftSubmission(accepted: matches)
    guard !isClosed, !Task.isCancelled else { return }
    do {
      try saveFirstInput(nil)
      error = nil
    } catch {
      self.error = error.localizedDescription
    }
    await conversation?.refresh()
    guard !isClosed, !Task.isCancelled else { return }
    requestRefresh(.threadList)
  }
}

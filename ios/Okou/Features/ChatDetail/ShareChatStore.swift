import CCState
import ChatData
import Foundation

/// One extension invocation owns its draft, uploads and explicit first-message delivery.
@MainActor
final class ShareChatStore {
  enum Delivery: Equatable { case editing, sending, failed, sent, blocked }

  struct Attempt: Equatable {
    let threadID = UUID().uuidString.lowercased()
    let messageID = UUID().uuidString.lowercased()
    let sortEventID = UUID().uuidString.lowercased()
    var creationRequested = false
    var created = false
    var needsReconciliation = false
  }

  struct Content: Equatable {
    var text = ""
    var files: [ShareAttachmentSelection.File]
    var uploaded: [UUID: ChatAttachment] = [:]
    var attempt: Attempt?
    var delivery = Delivery.editing
    var error: String?

    var canEdit: Bool {
      attempt == nil && delivery != .sending && delivery != .sent && delivery != .blocked
    }
    var canSend: Bool {
      delivery != .sending && delivery != .sent && delivery != .blocked
        && (!files.isEmpty || !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
    }
    var canCancel: Bool { delivery != .sending || attempt == nil }
  }

  let graph = CCState.Store()
  let initialContent: Content
  let value: Computed<Content>
  private let content: CCState.State<Content>
  private let selection: ShareAttachmentSelection
  private let commands: ChatCommands
  private let sync: ChatSync
  private let replaceText: Command<Void, String>
  private let removeFile: Command<Void, UUID>
  private var sendTask: Task<Void, Never>?
  private var closed = false

  init(client: APIClient, selection: ShareAttachmentSelection) {
    self.selection = selection
    sync = ChatSync(client: client)
    commands = ChatCommands(client: client, sync: sync)
    initialContent = Content(files: selection.files)
    let content = CCState.State(initialContent)
    self.content = content
    value = Computed { get in try get(content) }
    replaceText = Command { context, text in
      guard try context.get(content).canEdit else { return }
      try context.set(
        content,
        update: { previous in
          var next = previous
          next.text = text
          return next
        })
    }
    removeFile = Command { context, id in
      guard try context.get(content).canEdit else { return }
      try context.set(
        content,
        update: { previous in
          var next = previous
          next.files.removeAll { $0.id == id }
          return next
        })
    }
  }

  /// Synchronous confirmed delivery state for owner actions and their callers.
  var snapshot: Content {
    do { return try graph.get(content) } catch {
      preconditionFailure("Cannot read the share draft: \(error)")
    }
  }

  func edit(_ text: String) {
    guard !closed else { return }
    do { try graph.set(replaceText, text) } catch {
      preconditionFailure("Cannot edit the share draft: \(error)")
    }
  }

  func remove(_ id: UUID) {
    guard !closed else { return }
    do { try graph.set(removeFile, id) } catch {
      preconditionFailure("Cannot remove the shared attachment: \(error)")
    }
  }

  @discardableResult
  func send() async -> Bool {
    guard !closed, !Task.isCancelled, sendTask == nil, snapshot.canSend else { return false }
    update {
      $0.delivery = .sending
      $0.error = nil
    }
    let task = Task { [weak self] in
      guard let self else { return }
      await submit()
    }
    sendTask = task
    await task.value
    sendTask = nil
    return !closed && snapshot.delivery == .sent
  }

  private func submit() async {
    do {
      try ensureOpen()
      for file in snapshot.files where snapshot.uploaded[file.id] == nil {
        let uploaded = try await commands.uploadAttachment(
          file: file.url, filename: file.filename, contentType: file.contentType)
        try ensureOpen()
        update { $0.uploaded[file.id] = uploaded }
      }
      var attempt = snapshot.attempt ?? Attempt()
      update { $0.attempt = attempt }
      if attempt.creationRequested && !attempt.created {
        do {
          try await sync.confirmThreadAvailable(threadID: attempt.threadID)
          try ensureOpen()
          attempt.created = true
        } catch is UnavailableChatThread {
          attempt.creationRequested = false
        }
        try ensureOpen()
        update { $0.attempt = attempt }
      }
      if !attempt.created {
        attempt.creationRequested = true
        update { $0.attempt = attempt }
        let thread = try await commands.createThread(clientThreadID: attempt.threadID)
        try ensureOpen()
        guard thread.id == attempt.threadID else { throw APIClientError.incompatibleData }
        attempt.created = true
        update { $0.attempt = attempt }
      }
      if attempt.needsReconciliation {
        let history = try await sync.eventHistory(threadID: attempt.threadID)
        try ensureOpen()
        if history.messages.contains(where: { $0.id == attempt.messageID }) {
          update { $0.delivery = .sent }
          return
        }
      }
      attempt.needsReconciliation = true
      update { $0.attempt = attempt }
      let current = snapshot
      _ = try await commands.send(
        threadID: attempt.threadID, text: current.text,
        attachments: current.files.compactMap { current.uploaded[$0.id] },
        clientEventID: attempt.messageID, chatThreadSortEventID: attempt.sortEventID)
      try ensureOpen()
      update { $0.delivery = .sent }
    } catch {
      guard !closed, !Task.isCancelled else { return }
      let status = (error as? APIClientError)?.statusCode
      update {
        $0.delivery =
          status.map { [401, 403, 426].contains($0) } == true
            || error is ExtensionAuthentication.SessionError ? .blocked : .failed
        $0.error =
          $0.delivery != .blocked && $0.attempt?.needsReconciliation == true
          ? String(
            localized: "Send not confirmed. Retry to check before sending again.",
            table: "ShareChat")
          : error.localizedDescription
      }
    }
  }

  func close() {
    closed = true
    sendTask?.cancel()
    commands.closeFileCache()
  }

  private func ensureOpen() throws {
    try Task.checkCancellation()
    if closed { throw CancellationError() }
  }

  private func update(_ change: (inout Content) -> Void) {
    do {
      try graph.set(
        content,
        update: { previous in
          var next = previous
          change(&next)
          return next
        })
    } catch { preconditionFailure("Cannot update the share draft: \(error)") }
  }

  isolated deinit { sendTask?.cancel() }
}

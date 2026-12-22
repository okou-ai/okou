import CCState
import ChatData
import ChatDomain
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
    var document = ChatDraftDocument()
    var files: [ComposerAttachment]
    var importingCount = 0
    var attempt: Attempt?
    var delivery = Delivery.editing
    var error: String?

    var text: String { document.text }
    var uploaded: [UUID: ChatAttachment] {
      Dictionary(
        uniqueKeysWithValues: files.compactMap { item in
          if case .ready(let file) = item.state { return (item.id, file) }
          return nil
        })
    }

    var canEdit: Bool {
      attempt == nil && delivery != .sending && delivery != .sent && delivery != .blocked
    }
    var canSend: Bool {
      delivery != .sending && delivery != .sent && delivery != .blocked
        && importingCount == 0 && document.isSupported
        && hasContent
    }
    var hasContent: Bool { !files.isEmpty || !document.trimmingWhitespace().parts.isEmpty }
    var hasFailedUpload: Bool {
      files.contains { if case .failed = $0.state { true } else { false } }
    }
    var canCancel: Bool { delivery != .sending || attempt == nil }
  }

  let graph = CCState.Store()
  let initialContent: Content
  let value: Computed<Content>
  let editor: ComposerEditor
  private let content: CCState.State<Content>
  private let selection: ShareAttachmentSelection
  private let commands: ChatCommands
  private let sync: ChatSync
  private let allowsSharing: @MainActor () async -> Bool
  private let replaceDocument: Command<Void, ChatDraftDocument>
  private let removeFile: Command<Void, UUID>
  private var sendTask: Task<Void, Never>?
  private var imports: [UUID: Task<Void, Never>] = [:]
  private var closed = false

  init(
    client: APIClient, selection: ShareAttachmentSelection,
    allowsSharing: @escaping @MainActor () async -> Bool
  ) {
    self.selection = selection
    self.allowsSharing = allowsSharing
    editor = ComposerEditor(graph: graph)
    sync = ChatSync(client: client)
    commands = ChatCommands(client: client, sync: sync)
    var document = ChatDraftDocument()
    if let url = selection.webURL { document.replaceText(url.absoluteString + "\n") }
    initialContent = Content(
      document: document,
      files: selection.files.map {
        ComposerAttachment(
          id: $0.id,
          file: ImportedAttachmentFile(
            url: $0.url, filename: $0.filename, contentType: $0.contentType, size: $0.size,
            thumbnail: $0.thumbnail),
          state: .selected)
      })
    let content = CCState.State(initialContent)
    self.content = content
    value = Computed { get in try get(content) }
    replaceDocument = Command { context, document in
      guard try context.get(content).canEdit else { return }
      try context.set(
        content,
        update: { previous in
          var next = previous
          next.document = document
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
    var document = snapshot.document
    document.replaceText(text)
    edit(document)
  }

  func edit(_ document: ChatDraftDocument) {
    guard !closed else { return }
    do { try graph.set(replaceDocument, document) } catch {
      preconditionFailure("Cannot edit the share draft: \(error)")
    }
  }

  func remove(_ id: UUID) {
    guard !closed, snapshot.canEdit else { return }
    let file = snapshot.files.first(where: { $0.id == id })?.file
    do { try graph.set(removeFile, id) } catch {
      preconditionFailure("Cannot remove the shared attachment: \(error)")
    }
    file?.remove()
  }

  @discardableResult
  func send() async -> Bool {
    // Resigning the shared native editor commits any marked text before capture.
    editor.dismissKeyboard()
    guard !closed, !Task.isCancelled, sendTask == nil, snapshot.canSend else { return false }
    let previousDelivery = snapshot.delivery
    update { $0.delivery = .sending }
    let task = Task { [weak self] in
      guard let self else { return }
      // The extension cannot read the App sandbox's saved consent. Ask before any upload,
      // retaining this attempt so concurrent taps cannot start a second confirmation/send.
      let allowed = await allowsSharing()
      guard !closed, !Task.isCancelled else { return }
      guard allowed else {
        update { $0.delivery = previousDelivery }
        return
      }
      update { $0.error = nil }
      await submit()
    }
    sendTask = task
    await task.value
    sendTask = nil
    return !closed && snapshot.delivery == .sent
  }

  func importImages(_ providers: [NSItemProvider]) {
    guard !closed, snapshot.canEdit else { return }
    let id = UUID()
    update { $0.importingCount += 1 }
    imports[id] = Task { [weak self] in
      guard let self else { return }
      defer {
        imports[id] = nil
        if !closed { update { $0.importingCount -= 1 } }
      }
      do {
        for provider in providers {
          let file = try await AttachmentFileImporter.image(from: provider)
          guard !closed, !Task.isCancelled, snapshot.canEdit else {
            file.remove()
            return
          }
          update { $0.files.append(ComposerAttachment(file: file, state: .selected)) }
        }
      } catch {
        guard !closed, !Task.isCancelled else { return }
        update { $0.error = error.localizedDescription }
      }
    }
  }

  private func submit() async {
    do {
      try ensureOpen()
      try await uploadFiles()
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
      let reconciling = attempt.needsReconciliation
      attempt.needsReconciliation = true
      update { $0.attempt = attempt }
      let current = snapshot
      _ = try await commands.send(
        threadID: attempt.threadID, text: current.text,
        attachments: current.files.compactMap { current.uploaded[$0.id] },
        document: current.document,
        clientEventID: attempt.messageID, chatThreadSortEventID: attempt.sortEventID,
        reconciling: reconciling)
      try ensureOpen()
      update { $0.delivery = .sent }
    } catch {
      guard !closed, !Task.isCancelled else { return }
      let status = (error as? APIClientError)?.statusCode
      update {
        $0.delivery =
          status.map { [401, 403, 426].contains($0) } == true
            || error is ExtensionAuthentication.SessionError ? .blocked : .failed
        // Upload failures already have a notice in the shared attachment chip.
        guard !$0.hasFailedUpload else { return }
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
    editor.dismissKeyboard()
    closed = true
    sendTask?.cancel()
    for task in imports.values { task.cancel() }
    for file in snapshot.files { file.file.remove() }
    commands.closeFileCache()
  }

  private func uploadFiles() async throws {
    for item in snapshot.files where snapshot.uploaded[item.id] == nil {
      updateFile(item.id, .uploading(0))
      do {
        let file = item.file
        let uploaded = try await commands.uploadAttachment(
          file: file.url, filename: file.filename, contentType: file.contentType
        ) { [weak self] fraction in
          Task { @MainActor [weak self] in
            guard let self, !closed,
              let current = snapshot.files.first(where: { $0.id == item.id }),
              case .uploading = current.state
            else { return }
            updateFile(item.id, .uploading(fraction))
          }
        }
        try ensureOpen()
        updateFile(item.id, .ready(uploaded))
      } catch {
        if !closed, !Task.isCancelled { updateFile(item.id, .failed(error.localizedDescription)) }
        throw error
      }
    }
  }

  private func updateFile(_ id: UUID, _ state: ComposerAttachment.UploadState) {
    update {
      guard let index = $0.files.firstIndex(where: { $0.id == id }) else { return }
      $0.files[index].state = state
    }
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

  isolated deinit {
    sendTask?.cancel()
    for task in imports.values { task.cancel() }
  }
}

import ChatDomain
import Foundation

/// One independently acknowledged write in a Stop action. Keep its identity for a manual retry.
public struct ChatStopEvent: Sendable {
  public enum Target: Hashable, Sendable {
    case queued(String)
    case run(String)
  }

  public let target: Target
  public let id = UUID().uuidString.lowercased()

  public init(_ target: Target) { self.target = target }

  public static func targets(in history: ChatHistory) -> [Target] {
    history.queuedEventIDs.map(Target.queued) + history.activeRunIDs.map(Target.run)
  }
}

/// Workspace-scoped mutations. Read synchronization belongs to ChatSync.
public actor ChatCommands {
  public nonisolated let artifacts: ChatArtifacts
  public nonisolated var remoteDevices: ChatRemoteDevices { ChatRemoteDevices(client: client) }
  public nonisolated let voiceInput: VoiceInputClient
  public nonisolated let permissions: ChatPermissions
  public nonisolated let batchPermissions: ChatBatchPermissions
  let client: APIClient
  /// Approval cards (mail drafts, shell access) call the API directly with this client.
  public nonisolated var approvalClient: APIClient { client }
  public nonisolated let connectorActions: ChatConnectorService
  private let sync: ChatSync
  private var sendingThreads = Set<String>()
  private var writingReadState = false
  private var readStateWaiters: [CheckedContinuation<Void, Never>] = []

  public init(client: APIClient, sync: ChatSync) {
    voiceInput = VoiceInputClient(client: client)
    artifacts = ChatArtifacts(client: client)
    permissions = ChatPermissions(client: client)
    batchPermissions = ChatBatchPermissions(client: client)
    self.client = client
    connectorActions = ChatConnectorService(client: client)
    self.sync = sync
  }

  public func createThread(
    modelSelection: ChatModelSelection? = nil,
    reasoningEffort: String? = nil, composerOptions: ChatComposerOptions? = nil,
    projectID: String? = nil,
    clientThreadID: String = UUID().uuidString
  ) async throws -> ChatThread {
    let selection = try await newThreadSelection(modelSelection, reasoningEffort: reasoningEffort)
    let body = CreateThreadBody(
      clientThreadId: clientThreadID,
      eventId: UUID().uuidString, model: selection.model,
      serviceTier: selection.serviceTier,
      reasoningEffort: selection.reasoningEffort,
      projectId: projectID)
    let created: CreatedThread = try await client.request(
      "/api/chat-threads", method: "POST", body: JSONEncoder().encode(body))
    return ChatThread(
      id: created.id, title: created.title ?? "", projectId: projectID,
      selectedModel: created.selectedModel, createdAt: created.createdAt,
      updatedAt: created.createdAt, sortAt: created.createdAt,
      pinnedAt: nil, pinOrder: nil,
      modelSettings: selection.model.flatMap { model in
        selection.reasoningEffort.map { [model: ThreadModelSetting(effort: $0)] }
      } ?? [:], serviceTier: selection.serviceTier, indicator: nil)
  }

  func newThreadSelection(_ selection: ChatModelSelection?, reasoningEffort: String?)
    async throws -> ThreadModelSelection
  {
    if let selection {
      return ThreadModelSelection(
        model: selection.model, serviceTier: selection.serviceTier, reasoningEffort: reasoningEffort
      )
    }
    let models: UserModelsResponse = try await client.request("/api/v2/models")
    return resolveThreadModelSelection(userModels: models)
  }

  public func validateAttachment(_ id: String) async throws {
    _ = try await client.data(
      "/api/web/file-url", query: [URLQueryItem(name: "file_id", value: id)])
  }

  public func uploadAttachment(
    file: URL, filename: String, contentType: String,
    progress: @escaping @Sendable (Double) -> Void = { _ in }
  ) async throws -> ChatAttachment {
    let uploaded = try await ChatAttachmentUpload(client: client).upload(
      file: file, filename: filename, contentType: contentType, progress: progress)
    // Upload is already committed. A failed disposable cache must not turn it into a failed upload.
    if let retained = try? ChatAttachmentFile.retaining(
      file, filename: uploaded.filename, attachmentID: uploaded.id)
    {
      artifacts.retainUpload(retained, id: uploaded.id)
    }
    return uploaded
  }

  public func downloadAttachment(
    _ attachment: ChatMessageAttachment, thumbnail: Bool = false
  ) async throws -> ChatAttachmentFile? {
    let artifact = ChatArtifact(
      source: .file(attachment.downloadID), filename: attachment.filename,
      contentType: attachment.contentType, size: attachment.size)
    if thumbnail { return try await artifacts.thumbnail(artifact, webURL: client.baseURL).1 }
    return try await artifacts.download(artifact).1
  }

  public nonisolated func closeFileCache() { artifacts.closeFileCache() }

  public func send(
    thread: ChatThread, text: String, attachments: [ChatAttachment] = [],
    document: ChatDraftDocument? = nil,
    clientEventID: String = UUID().uuidString,
    chatThreadSortEventID: String = UUID().uuidString,
    computerAccess: ChatComputerAccess? = nil,
    sourceRunID: String? = nil,
    reconciling: Bool = false
  )
    async throws -> SendReceipt
  {
    try await send(
      threadID: thread.id, text: text, attachments: attachments, document: document,
      clientEventID: clientEventID, chatThreadSortEventID: chatThreadSortEventID,
      computerAccess: computerAccess,
      sourceRunID: sourceRunID, reconciling: reconciling)
  }

  /// Like Web, a message carries no model settings: the chat's saved model, effort and Fast
  /// setting apply, and the member default changes only through `saveDefault`. It carries
  /// Computer Use or cloud browser access only for an explicit `computerAccess` choice;
  /// otherwise the chat keeps its saved access.
  public func send(
    threadID: String, text: String, attachments: [ChatAttachment] = [],
    document: ChatDraftDocument? = nil,
    clientEventID: String = UUID().uuidString,
    chatThreadSortEventID: String = UUID().uuidString,
    computerAccess: ChatComputerAccess? = nil,
    sourceRunID: String? = nil,
    reconciling: Bool = false
  )
    async throws -> SendReceipt
  {
    var body = try messageBody(
      text: text, attachments: attachments, document: document,
      clientEventID: clientEventID, computerAccess: computerAccess,
      sortEventID: chatThreadSortEventID)
    body.threadId = threadID
    body.sourceRunId = sourceRunID
    guard sendingThreads.insert(threadID).inserted else {
      throw ChatError.operationInProgress
    }
    defer { sendingThreads.remove(threadID) }

    if reconciling {
      let history = try await sync.eventHistory(threadID: threadID)
      try Task.checkCancellation()
      if history.messages.contains(where: { $0.id == clientEventID }) {
        return SendReceipt(threadID: threadID, clientEventID: clientEventID)
      }
    }

    do {
      let result: ChatSendResponse = try await client.request(
        "/api/chat/events", method: "POST", body: JSONEncoder().encode(body))
      return SendReceipt(threadID: result.threadId, clientEventID: clientEventID)
    } catch is CancellationError {
      throw CancellationError()
    } catch let error as APIClientError {
      if let status = error.statusCode, (400..<500).contains(status) { throw error }
      throw ChatError.sendUncertain(error.localizedDescription)
    } catch {
      throw ChatError.sendUncertain(error.localizedDescription)
    }
  }

  public func stop(thread: ChatThread) async throws {
    let current = try await sync.eventHistory(threadID: thread.id)
    let events = ChatStopEvent.targets(in: current).map(ChatStopEvent.init)
    let failures = try await stop(threadID: thread.id, events: events)
    if let failure = failures.first { throw failure.error }
  }

  public struct StopFailure: Sendable {
    public let event: ChatStopEvent
    public let error: Error
  }

  /// Recall in queue order before interrupting live work so the next input cannot start early.
  /// A failure belongs to its target. Only cancellation or a blocked session stops the batch.
  public func stop(threadID: String, events: [ChatStopEvent]) async throws -> [StopFailure] {
    var failures: [StopFailure] = []
    try await withThrowingTaskGroup(of: StopFailure?.self) { group in
      var sessionFailure: Error?
      for event in events {
        if let sessionFailure {
          failures.append(StopFailure(event: event, error: sessionFailure))
          continue
        }
        switch event.target {
        case .queued:
          if let failure = try await submitStop(event, threadID: threadID) {
            failures.append(failure)
            if (failure.error as? APIClientError)?.statusCode == 401 {
              sessionFailure = failure.error
            }
          }
        case .run:
          group.addTask {
            try await self.submitStop(event, threadID: threadID)
          }
        }
      }
      for try await failure in group {
        if let failure { failures.append(failure) }
      }
    }
    return failures
  }

  private func submitStop(_ event: ChatStopEvent, threadID: String) async throws -> StopFailure? {
    try Task.checkCancellation()
    do {
      let body: Data
      switch event.target {
      case .queued(let id):
        body = try JSONEncoder().encode(
          RevokeBody(threadId: threadID, revokesEventId: id, clientEventId: event.id))
      case .run(let id):
        body = try JSONEncoder().encode(
          InterruptBody(threadId: threadID, interruptsRunId: id, clientEventId: event.id))
      }
      let _: ChatSendResponse = try await client.request(
        "/api/chat/events", method: "POST", body: body)
      return nil
    } catch {
      try Task.checkCancellation()
      if (error as? APIClientError)?.statusCode == 426 { throw error }
      return StopFailure(event: event, error: error)
    }
  }

  @discardableResult
  public func markRead(threadID: String, through boundary: ChatHistory.ReadBoundary? = nil)
    async throws -> Date?
  {
    await acquireReadState()
    defer { releaseReadState() }
    try Task.checkCancellation()
    await sync.changeReadState(.invalidated)
    do {
      let query = boundary.map { [URLQueryItem(name: "throughEventId", value: $0.eventID)] } ?? []
      let state: ThreadReadState = try await client.request(
        "/api/chat-threads/\(threadID)/mark-read", method: "POST", query: query)
      // Never let a wider receipt clear an unseen delivery in the shared cache or sidebar.
      let watermark = state.lastReadAt.map { min($0, boundary?.watermark ?? $0) }
      await sync.changeReadState(.read(threadID: threadID, through: watermark))
      return watermark
    } catch {
      await sync.changeReadState(.invalidated)
      throw error
    }
  }

  public func markUnread(threadID: String) async throws {
    await acquireReadState()
    defer { releaseReadState() }
    try Task.checkCancellation()
    await sync.changeReadState(.invalidated)
    do {
      let _: ThreadReadState = try await client.request(
        "/api/chat-threads/\(threadID)/mark-unread", method: "POST")
      await sync.changeReadState(.unread(threadID: threadID))
    } catch {
      await sync.changeReadState(.invalidated)
      throw error
    }
  }

  public func markAllRead() async throws {
    await acquireReadState()
    defer { releaseReadState() }
    try Task.checkCancellation()
    let baseline = await sync.cachedIndicators()
    await sync.changeReadState(.invalidated)
    do {
      try await client.data(
        "/api/chat-thread-unreads/mark-read", method: "POST",
        body: Data("{}".utf8))
      await sync.changeReadState(.allRead(baseline: baseline))
    } catch {
      await sync.changeReadState(.invalidated)
      throw error
    }
  }

  // Actor reentrancy must not let an automatic read finish after a manual unread.
  private func acquireReadState() async {
    if writingReadState {
      await withCheckedContinuation { readStateWaiters.append($0) }
    } else {
      writingReadState = true
    }
  }

  private func releaseReadState() {
    if readStateWaiters.isEmpty {
      writingReadState = false
    } else {
      readStateWaiters.removeFirst().resume()
    }
  }

  public func setPinned(
    threadID: String, pinned: Bool, eventID: String, pinOrder: String? = nil
  ) async throws {
    var query = [URLQueryItem(name: "eventId", value: eventID)]
    if pinned, let pinOrder { query.append(URLQueryItem(name: "pinOrder", value: pinOrder)) }
    if pinned {
      try await client.data("/api/chat-threads/\(threadID)/pin", method: "POST", query: query)
    } else {
      try await client.data("/api/chat-threads/\(threadID)/unpin", method: "POST", query: query)
    }
  }

  /// Moves a pinned chat to an explicit fractional rank without touching its activity.
  public func setPinOrder(threadID: String, pinOrder: String, eventID: String) async throws {
    try await client.data(
      "/api/chat-threads/\(threadID)/pin-order", method: "POST",
      body: JSONEncoder().encode(["pinOrder": pinOrder, "eventId": eventID]))
  }

  public func setMuted(threadID: String, muted: Bool, eventID: String) async throws {
    let query = [URLQueryItem(name: "eventId", value: eventID)]
    if muted {
      try await client.data("/api/chat-threads/\(threadID)/mute", method: "POST", query: query)
    } else {
      try await client.data("/api/chat-threads/\(threadID)/unmute", method: "POST", query: query)
    }
  }

  public func setArchived(threadID: String, archived: Bool, eventID: String? = nil) async throws {
    let query = eventID.map { [URLQueryItem(name: "eventId", value: $0)] } ?? []
    if archived {
      try await client.data("/api/chat-threads/\(threadID)/archive", method: "POST", query: query)
    } else {
      try await client.data("/api/chat-threads/\(threadID)/unarchive", method: "POST", query: query)
    }
  }

  /// Permanently deletes the chat. The server stops its running work and pauses linked
  /// automations.
  public func deleteThread(threadID: String, eventID: String) async throws {
    try await client.data(
      "/api/chat-threads/\(threadID)", method: "DELETE",
      query: [URLQueryItem(name: "eventId", value: eventID)])
  }

  public func rename(threadID: String, title: String, eventID: String) async throws {
    let body = try JSONEncoder().encode(["title": title, "eventId": eventID])
    try await client.data("/api/chat-threads/\(threadID)/rename", method: "POST", body: body)
  }

  private struct CreateThreadBody: Encodable {
    let clientThreadId: String
    let eventId: String
    /// Nil is Auto and is sent as an explicit JSON null.
    let model: String?
    let serviceTier: String?
    let reasoningEffort: String?
    let projectId: String?

    enum CodingKeys: String, CodingKey {
      case clientThreadId, eventId, model, serviceTier, reasoningEffort, projectId
    }

    func encode(to encoder: Encoder) throws {
      var container = encoder.container(keyedBy: CodingKeys.self)
      try container.encode(clientThreadId, forKey: .clientThreadId)
      try container.encode(eventId, forKey: .eventId)
      try container.encode(model, forKey: .model)
      try container.encodeIfPresent(serviceTier, forKey: .serviceTier)
      try container.encodeIfPresent(reasoningEffort, forKey: .reasoningEffort)
      try container.encodeIfPresent(projectId, forKey: .projectId)
    }
  }
  func messageBody(
    text: String, attachments: [ChatAttachment], document: ChatDraftDocument?,
    clientEventID: String, computerAccess: ChatComputerAccess?,
    sortEventID: String = UUID().uuidString.lowercased()
  ) throws -> SendBody {
    let prompt = text.trimmingCharacters(in: .whitespacesAndNewlines)
    let document = document?.trimmingWhitespace()
    guard !prompt.isEmpty || !attachments.isEmpty || document?.parts.isEmpty == false else {
      throw ChatError.invalidContract("Enter a message before sending.")
    }
    guard UUID(uuidString: clientEventID) != nil else {
      throw ChatError.invalidContract("Invalid message identity.")
    }
    var message =
      document
      ?? ChatDraftDocument(
        parts: prompt.isEmpty ? [] : [.object(["type": .string("text"), "text": .string(prompt)])])
    let existingFiles = Set(
      message.parts.compactMap { $0["type"]?.string == "file" ? $0["fileId"]?.string : nil })
    message.parts += attachments.filter { !existingFiles.contains($0.id) }.map {
      .object([
        "type": .string("file"), "fileId": .string($0.id),
        "filenameSnapshot": .string($0.filename), "contentType": .string($0.contentType)
      ])
    }
    return SendBody(
      chatThreadSortEventId: sortEventID, clientEventId: clientEventID,
      prompt: prompt.isEmpty
        ? (document?.hasFeedback == true
          ? "(see quoted passages)"
          : (document?.hasTextContent == true ? "(see references)" : "(see attached files)"))
        : prompt,
      userMessage: message,
      hasTextContent: !prompt.isEmpty || document?.hasTextContent == true,
      computerAccess: computerAccess)
  }

  struct SendBody: Encodable {
    var threadId: String?
    let chatThreadSortEventId: String
    var sourceRunId: String?
    let clientEventId: String
    let prompt: String
    let userMessage: ChatDraftDocument
    let hasTextContent: Bool
    let computerAccess: ChatComputerAccess?
    enum Keys: String, CodingKey {
      case threadId, prompt, clientEventId, chatThreadSortEventId, userMessage
      case hasTextContent, sourceRunId, computerUseHostId, cloudBrowserEnabled
    }
    func encode(to encoder: Encoder) throws {
      var container = encoder.container(keyedBy: Keys.self)
      try container.encodeIfPresent(threadId, forKey: .threadId)
      try container.encode(prompt, forKey: .prompt)
      try container.encode(clientEventId, forKey: .clientEventId)
      try container.encode(chatThreadSortEventId, forKey: .chatThreadSortEventId)
      try container.encode(userMessage, forKey: .userMessage)
      try container.encode(hasTextContent, forKey: .hasTextContent)
      try container.encodeIfPresent(sourceRunId, forKey: .sourceRunId)
      // An omitted pair keeps the chat's saved access; explicit null clears the host.
      if let computerAccess {
        try container.encode(computerAccess.computerUseHostId, forKey: .computerUseHostId)
        try container.encode(computerAccess.cloudBrowserEnabled, forKey: .cloudBrowserEnabled)
      }
    }
  }
  private struct InterruptBody: Encodable {
    let threadId: String
    let interruptsRunId: String
    let clientEventId: String
  }
  private struct RevokeBody: Encodable {
    let threadId: String
    let revokesEventId: String
    let clientEventId: String
  }
}
